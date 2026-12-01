(ns co.multiply.remontoire.http
  "The Streamable HTTP transport, on the JDK's own HTTP server.

   The MCP endpoint is `/mcp`, POST only. Quick protocol methods are answered
   with plain JSON; a `tools/call` gets an SSE stream — opened immediately,
   heartbeated with progress while the work runs, closed after its one
   response message (§4). Nothing here initiates messages, so there is no GET
   stream to offer and GET is 405 — news reaches the model by riding
   responses instead (§5). Beside it, `/probe` is a sessionless GET answering
   the server's identity for discovery and health checks (§11), and
   `/upload/<session-id>/<name>` takes a file by PUT into that session's
   upload directory."
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [co.multiply.quiescent.impl.executor :as q.exec]
    [co.multiply.remontoire.mcp :as mcp]
    [co.multiply.remontoire.session :as session]
    [co.multiply.remontoire.tee :as tee]
    [co.multiply.remontoire.upload :as upload])
  (:import
    [clojure.lang ExceptionInfo]
    [com.sun.net.httpserver Headers HttpExchange HttpHandler HttpServer]
    [java.io IOException OutputStream]
    [java.net InetSocketAddress ServerSocket URI]
    [java.nio.charset StandardCharsets]
    [java.util Base64 Base64$Decoder]))


(def json-content-type "application/json; charset=utf-8")


(def sse-content-type "text/event-stream; charset=utf-8")


(def tunnelled-attribute
  "Set on an exchange that did not arrive on this server's own socket: a
   node serving what its gateway sent it (§15)."
  "co.multiply.remontoire/tunnelled")


(def admitted-attribute
  "Set on a tunnelled exchange whose requests were registered for
   cancellation before it was handed to a handler: the context
   `mcp/admit` returned, whose records stay with whoever made them."
  "co.multiply.remontoire/admitted")


(def answers-attribute
  "Set on a tunnelled exchange ahead of the write that answers its request
   on an event stream: the one message that carries every response the
   request is owed. A node says so with that write, and its gateway
   counts the request answered by what it is told (§15)."
  "co.multiply.remontoire/answers")


(def ^:private heartbeat-ms
  "The longest an open stream stays quiet — the keepalive cadence for a
   silent eval: the client's idle timer wants messages, and a failed beat
   is the only way the JDK server ever learns the client hung up."
  15000)


(def ^:private poll-ms
  "How often an open stream checks the bank for fresh output — the drain
   latency: a `println` reaches the progress display within about a second
   of being written (§4), rather than waiting for the next keepalive."
  1000)


(defn encode
  "data.json escapes both `/` and every non-ASCII character by default. Both are
   valid JSON and neither is necessary over a UTF-8 body — and a project whose
   premise is that escaping layers eat backslashes should not add a layer of its
   own for decoration (§1)."
  [x]
  (json/write-str x :escape-slash false :escape-unicode false
    ;; data.json writes a keyword key by its `name`, dropping the namespace
    ;; the stateless era's `_meta` keys live by
    ;; (`io.modelcontextprotocol/serverInfo`).
    :key-fn #(if (keyword? %) (subs (str %) 1) (str %))))


(defn header
  [exchange ^String k]
  (Headers/.getFirst (HttpExchange/.getRequestHeaders exchange) k))


(defn- connection!
  "The legacy wire's connection for this request (§11). An `initialize`
   opens one: a fresh id is minted and set on the response header, any id
   the request presented deliberately ignored — the client's own
   reconnects arrive bare (measured 2026-08-04). Anything else refreshes
   the id it carries, known or not, and a request carrying none has no
   connection, which costs it only the tool-list announcement. No session
   hangs off the id: a tool call names its own."
  [exchange payload]
  (let [init? (let [im? #(= "initialize" (:method %))]
                (boolean (if (sequential? payload) (some im? payload) (im? payload))))]
    (if init?
      (let [cid (session/connect!)]
        (Headers/.set (HttpExchange/.getResponseHeaders exchange) "Mcp-Session-Id" cid)
        cid)
      (some-> (header exchange "Mcp-Session-Id") session/connected!))))


(defn- named-sessions
  "The sessions a payload's tool calls name in their arguments, each once
   — a batch may name several. Unchecked: what they are used for must not
   mint."
  [payload]
  (into []
    (comp (filter map?) (keep #(get-in % [:params :arguments :session-id])) (distinct))
    (if (sequential? payload) payload [payload])))


(defn- note-address!
  "Record how the client addressed this request, for `sid`: the `Host` it
   named, or what a proxy in front says the client named. A guess at the
   server's outside address, which the server cannot know — good on a
   direct connection, plausible behind a proxy that forwards the original
   host, and wrong behind one that does neither."
  [exchange sid]
  (let [forwarded #(some-> (header exchange %) (str/split #",") first str/trim not-empty)]
    (when-let [host (or (forwarded "X-Forwarded-Host") (header exchange "Host"))]
      (session/address! sid (str (or (forwarded "X-Forwarded-Proto") "http") "://" host)))))


(defn origin-allowed?
  "Non-browser clients send no Origin at all; browsers always do. So absence is
   the normal case and presence is the one to check. Nothing is allowed by
   default, and no CORS headers are ever emitted — §4's failure mode is an
   Access-Control-Allow-Origin added later to make some browser test pass."
  [exchange allowed]
  (let [origin (header exchange "Origin")]
    (or (nil? origin) (contains? allowed origin))))


(defn- mark-delivered!
  "The response reached the client — only now do the delivery and told-once
   marks land (§5)."
  [response]
  (doseq [r (if (sequential? response) response [response])]
    (when-let [mark! (::mcp/delivered (meta r))]
      (mark!))))


(defn- accepts-sse?
  [exchange]
  (some-> (header exchange "Accept") (str/includes? "text/event-stream")))


(defn- wants-stream?
  "SSE is reserved for `tools/call`, the only method that waits — the quick
   protocol methods stay on the plain JSON path, so a client quirk in SSE
   handling can never break the handshake."
  [payload]
  (let [call? #(= "tools/call" (:method %))]
    (boolean (if (sequential? payload) (some call? payload) (call? payload)))))


(defn- write-frame!
  "Write one SSE frame and say whether it went out: a failed write is the
   only way the JDK server ever learns that the client hung up. The flush
   matters twice over: chunked encoding buffers, and an unflushed heartbeat
   neither feeds the client's idle timer nor detects a hangup. Frames stay
   whole because one thread writes at a time — the heartbeat under
   `done`'s lock and only while it is undelivered, the answering thread
   only after delivering it under the same lock (`respond-sse!`)."
  [out ^String frame]
  (try
    (OutputStream/.write out (String/.getBytes frame StandardCharsets/UTF_8))
    (OutputStream/.flush out)
    true
    (catch IOException _ false)))


(defn- beat-frame
  "One heartbeat: a `notifications/progress` message when the client
   attached a token — its idle timer counts MCP messages, not bytes
   (measured 2026-08-04: comment beats fed TCP but the client still aborted
   at 300 s of \"no response or progress\") — and a bare SSE comment
   otherwise, which at least makes a hangup noticeable to the server as a
   failed write."
  [token n message]
  (if token
    (str "data: "
      (encode {:jsonrpc "2.0"
               :method  "notifications/progress"
               :params  {:progressToken token
                         :progress      n
                         :message       message}})
      "\n\n")
    ": hb\n\n"))


(defn- write-beat!
  "Write a heartbeat while the response is still pending. The answering
   thread delivers `done` under the same lock, so a beat in progress
   finishes before the final response and no beat can follow it."
  [send! done sids frame]
  (locking done
    (when-not (realized? done)
      (if (send! frame)
        ;; A successful write keeps each session named by the batch live
        ;; through its wait (§11). A refused handle can't mint a session.
        (do (run! session/refresh! sids) true)
        (do (deliver done ::gone) false)))))


(defn- heartbeat!
  "Two-speed narration on the stream until `done` delivers or a write fails.
   The loop polls the bank every `poll-ms` and beats the moment there is
   fresh output — every line since the last beat, untrimmed and all of
   them: the client renders the message verbatim and truncates its own
   display (observed 2026-08-04), and a server that pre-shortens for a UI
   it does not own destroys information twice. A silent eval gets a plain
   elapsed-time beat each `heartbeat-ms` instead, feeding the client's idle
   timer. The cursor advances only on an emitted beat, so nothing is ever
   dropped between beats. Every session in `sids` is kept fresh by a beat:
   a batch's later calls wait behind its earlier ones on this one stream.

   `display` is the call being waited on, as `mcp/call-tool` leaves it:
   `:token`, the progress token that call attached, and `:bank`, its
   eval's output once it has one. A beat goes out under that token and no
   other, and a bank not read before is read from its start.

   With `probe?` — the stateless wire, where a closed stream is the
   client's cancellation (§5) — an idle poll also writes a quiet SSE
   comment, so a hangup is noticed at the next poll or two and not at the
   next beat: at 15 s a beat comes too late for a client that left inside
   the 10 s task grace (measured 2026-11-24). A beat that fails delivers
   `::gone`, and nothing more is written to the stream."
  [send! done sids display probe?]
  (Thread/startVirtualThread
    (fn []
      (loop [n 1 seen nil cursor 0 polls 0 idle 0]
        (when (= ::beat (deref done poll-ms ::beat))
          (let [polls' (inc polls)
                secs   (quot (* polls' poll-ms) 1000)
                idle'  (+ idle (long poll-ms))
                {:keys [token bank]} @display
                cursor (if (identical? bank seen) cursor 0)
                [fresh total] (if bank
                                (tee/since bank cursor)
                                ["" cursor])
                said   (->> (str/split-lines fresh)
                         (remove str/blank?)
                         (str/join "\n"))]
            (cond
              (seq said)
              (when (write-beat! send! done sids (beat-frame token n (str said " · " secs " s")))
                (recur (inc n) bank (long total) polls' 0))

              (>= idle' heartbeat-ms)
              (when (write-beat! send! done sids (beat-frame token n (str "evaluating · " secs " s")))
                (recur (inc n) bank cursor polls' 0))

              (or (not probe?) (write-beat! send! done sids ": hb\n\n"))
              (recur n bank cursor polls' idle'))))))))


(defn- announce!
  "Say, on a tunnelled exchange, that the next write answers its request."
  [exchange]
  (when (HttpExchange/.getAttribute exchange tunnelled-attribute)
    (HttpExchange/.setAttribute exchange answers-attribute true)))


(defn- respond-sse!
  "Answer with an SSE stream: headers and a comment immediately — the
   client's per-request timer wants a first byte within 60 s (§5) — then
   heartbeats while `compute` runs, then the response as the stream's one
   message, then close, which is the client's cue that the call is done.
   Returns the response when its write went out, nil when the client was
   gone — the caller marks delivery only on the former. `changed?`, when
   given, is asked whether the client's tool list is stale; the stateless
   wire gives none, having `ttlMs` on the list itself. `disconnect!`, when
   given, is called on the first write that fails before the response has
   gone out — the stateless wire gives one, since there a closed stream
   cancels its request (§5); the legacy wire gives none, and a hangup
   costs it only the delivery marks."
  [exchange sids changed? display disconnect! compute]
  (Headers/.set (HttpExchange/.getResponseHeaders exchange) "Content-Type" sse-content-type)
  ;; 0 = chunked: the stream stays open until the exchange closes.
  (HttpExchange/.sendResponseHeaders exchange 200 0)
  (let [out   (HttpExchange/.getResponseBody exchange)
        done  (promise)
        send! (fn [frame]
                (or (write-frame! out frame)
                  (do (when disconnect! (disconnect!)) false)))]
    (when (send! ": open\n\n")
      (heartbeat! send! done sids display (some? disconnect!))
      (let [response (try (compute) (finally (locking done (deliver done ::done))))]
        (when (and (= ::done @done)
                ;; The one server-initiated notification this transport
                ;; speaks, and it rides a stream already open rather than a
                ;; GET channel it does not offer (§4): told the tool set
                ;; moved, the client re-fetches promptly (measured
                ;; 2026-08-04). Announced ahead of the response and
                ;; re-announced each stream until a `tools/list` actually
                ;; lands — losing one costs nothing.
                (or (nil? changed?) (not (changed?))
                  (send! (str "data: " (encode {:jsonrpc "2.0" :method "notifications/tools/list_changed"}) "\n\n")))
                (do (announce! exchange)
                  (send! (str "data: " (encode response) "\n\n")))
                ;; One more frame after the message: a final write can slip
                ;; into the send buffer of a socket the client already
                ;; abandoned, and marking on it burned an announcement once
                ;; (measured 2026-08-04). The probe draws the reset;
                ;; delivery counts only if both writes survive. Not through
                ;; `send!`: the flushed response has handed running work to
                ;; the client, who commonly hangs up the moment it has read
                ;; it, so a probe that fails withholds the marks and cancels
                ;; nothing.
                (write-frame! out ": end\n\n"))
          response)))))


(defn respond!
  [exchange status content-type ^String body]
  (let [bytes (when body (String/.getBytes body StandardCharsets/UTF_8))]
    (when content-type
      (Headers/.set (HttpExchange/.getResponseHeaders exchange) "Content-Type" content-type))
    ;; -1 means "no body"; 0 would mean chunked, which is how respond-sse!
    ;; holds its stream open.
    (HttpExchange/.sendResponseHeaders exchange status (if bytes (alength bytes) -1))
    (when bytes
      (with-open [out (HttpExchange/.getResponseBody exchange)]
        (OutputStream/.write out bytes)))))


(defn- decode-header-value
  "Undo the spec's `=?base64?…?=` sentinel for a header value that could not
   ride as plain ASCII (2026-07-28)."
  [^String v]
  (if (and v (str/starts-with? v "=?base64?") (str/ends-with? v "?=") (<= 11 (count v)))
    (try
      (let [^String encoded (subs v 9 (- (count v) 2))]
        (String. ^bytes (Base64$Decoder/.decode (Base64/getDecoder) encoded) StandardCharsets/UTF_8))
      (catch IllegalArgumentException _ nil))
    v))


(defn- modern-refusal
  "Why a stateless request is malformed at the HTTP binding, as
   `[code message]`, or nil. The headers restate the body so intermediaries
   can route without parsing it, and a mismatch is refused (2026-07-28).
   Notifications pass unchecked: nothing answers them either way."
  [exchange payload]
  (let [{:keys [id method params]} (when (map? payload) payload)
        mcp-name (decode-header-value (header exchange "Mcp-Name"))]
    (cond
      (not (map? payload))
      [-32600 "A stateless request is a single JSON-RPC message."]

      (nil? id) nil

      (not= mcp/protocol-version (get-in params [:_meta :io.modelcontextprotocol/protocolVersion]))
      [-32020 "Header mismatch: MCP-Protocol-Version header does not match _meta protocolVersion."]

      (not= method (header exchange "Mcp-Method"))
      [-32020 "Header mismatch: Mcp-Method header does not match the body's method."]

      (and (= "tools/call" method) (not= mcp-name (:name params)))
      [-32020 "Header mismatch: Mcp-Name header must carry the tool name."]

      (and (#{"tasks/get" "tasks/update" "tasks/cancel"} method) (not= mcp-name (:taskId params)))
      [-32020 "Header mismatch: Mcp-Name header must carry the request's taskId."])))


(defn- answer!
  "Answer `payload` with what `dispatch` makes of it, on either wire: an
   SSE stream for a `tools/call` when the client accepts one, plain JSON
   otherwise, 202 when only notifications came. Delivery marks land only
   after the write that carried them (§5). The sessions the calls name are
   the ones its heartbeats keep fresh, and the ones told how they were
   addressed. `dispatch` takes the payload and its request context."
  [exchange payload ctx changed? dispatch]
  (let [sids (named-sessions payload)]
    (run! #(note-address! exchange %) sids)
    ;; Heard from on arrival, not at its own call's turn: a batch's later
    ;; calls wait behind its earlier ones, whose admissions sweep the silent.
    (run! session/refresh! sids)
    (if (and (accepts-sse? exchange) (wants-stream? payload))
      ;; The display cell exists before any call does — the heartbeat loop
      ;; starts first — so each call fills it in as it starts: its progress
      ;; token, and its eval's bank once that is minted.
      (let [display     (atom nil)
            disconnect! (when (:stateless? ctx) (mcp/on-stream-close ctx (:id payload)))]
        (some-> (respond-sse! exchange sids changed? display disconnect!
                  #(dispatch payload (assoc ctx :display display)))
          (mark-delivered!)))
      (if-let [response (dispatch payload ctx)]
        (do (respond! exchange 200 json-content-type (encode response))
          ;; A client that timed out threw above instead, leaving its
          ;; entry owed, protected and announceable.
          (mark-delivered! response))
        ;; Notifications only: accepted, nothing to say back.
        (respond! exchange 202 nil nil)))))


(defn- serve-modern!
  "A stateless-wire request (§11), its headers already checked."
  [exchange payload peer fleet]
  (mcp/with-admission {:peer peer :stateless? true :fleet fleet} payload
    #(answer! exchange payload % nil mcp/handle-modern)))


(defn- serve-legacy!
  "A legacy-wire request: its connection rides `Mcp-Session-Id`, opened at
   `initialize`, and is what a stale tool list is announced to."
  [exchange payload peer fleet]
  (let [cid      (connection! exchange payload)
        ;; A node registers what its gateway sends as it arrives, in
        ;; order, and ahead of this thread (§15).
        admitted (when cid (HttpExchange/.getAttribute exchange admitted-attribute))]
    (mcp/with-admission (merge admitted {:peer peer :connection cid :fleet fleet}) payload
      (fn [ctx]
        ;; A tunnelled request's client fetched its tool list from the
        ;; gateway, which is the one to say when that list is stale (§15).
        (answer! exchange payload ctx
          (when (and cid (not (HttpExchange/.getAttribute exchange tunnelled-attribute)))
            #(mcp/tools-changed? cid))
          mcp/handle-payload)))))


(defn- serve!
  "Parse one POST body and serve it on its wire — stateless when the
   `MCP-Protocol-Version` header names the 2026-07-28 revision, legacy
   otherwise; both on one endpoint, which the revision blesses (§11).
   `fleet` is what the instance this door stands on is to a fleet, which
   every call in the request is served as (§15)."
  [exchange route fleet]
  (let [body    (slurp (HttpExchange/.getRequestBody exchange) :encoding "UTF-8")
        payload (json/read-str body :key-fn keyword)
        ;; getHostString, not getAddress: the string form without a reverse
        ;; DNS lookup. The port is ephemeral and omitted — tailnet addresses
        ;; are stable per device (§4), the host is the identity.
        peer    (InetSocketAddress/.getHostString
                  (HttpExchange/.getRemoteAddress exchange))
        modern? (= mcp/protocol-version (header exchange "MCP-Protocol-Version"))
        ;; Nothing but its own headers to check, and checked before it is
        ;; routed: what a malformed request is answered does not depend on
        ;; where it would have gone.
        refusal (when modern? (modern-refusal exchange payload))]
    (cond
      refusal
      (let [[code message] refusal]
        (respond! exchange 400 json-content-type
          (encode {:jsonrpc "2.0"
                   :id      (when (map? payload) (:id payload))
                   :error   {:code code :message message}})))

      (and route (route exchange {:kind :mcp :payload payload :body body :modern? modern? :peer peer})) nil
      modern? (serve-modern! exchange payload peer fleet)
      :else (serve-legacy! exchange payload peer fleet))))


(defn- handle-exchange!
  [exchange {:keys [allowed-origins route fleet]}]
  (try
    (cond
      (not (origin-allowed? exchange allowed-origins))
      (respond! exchange 403 "text/plain" "Forbidden origin")

      ;; The legacy wire's goodbye — never observed from claude-code,
      ;; whose reconnects abandon their old connection in silence
      ;; (measured 2026-08-04), but honored: the connection is forgotten.
      ;; Sessions are not its to end (§11). GET — the client offering to
      ;; open a server-initiated stream this transport does not speak (§4)
      ;; — falls through to the 405 below, which it tolerates.
      (= "DELETE" (HttpExchange/.getRequestMethod exchange))
      (if-let [cid (header exchange "Mcp-Session-Id")]
        (do (session/disconnect! cid)
          (respond! exchange 204 nil nil))
        (respond! exchange 400 "text/plain" "Mcp-Session-Id required"))

      (not= "POST" (HttpExchange/.getRequestMethod exchange))
      (respond! exchange 405 "text/plain" "Method not allowed")

      ;; The door's instance, not whatever the JVM is by now: a server is
      ;; started for one instance, and what it accepts is that instance's
      ;; to the end — through a batch that changes what the JVM is, and
      ;; past its own stop.
      :else (serve! exchange route fleet))
    (catch Throwable t
      (respond! exchange 400 json-content-type
        (encode {:jsonrpc "2.0"
                 :id      nil
                 :error   {:code    -32700
                           :message (str (Class/.getName (class t)) ": " (ex-message t))}})))
    (finally
      (HttpExchange/.close exchange))))


(defn- handle-probe!
  "The sessionless door: identity as plain JSON — nothing minted, no
   registry or session state touched — for the discovery and health
   probes that arrive from several operators, several times a day (§11).
   Same origin policy as `/mcp`; GET only, the whole point being a
   curl-friendly read."
  [exchange {:keys [allowed-origins]}]
  (try
    (cond
      (not (origin-allowed? exchange allowed-origins))
      (respond! exchange 403 "text/plain" "Forbidden origin")

      (not= "GET" (HttpExchange/.getRequestMethod exchange))
      (respond! exchange 405 "text/plain" "Method not allowed")

      :else
      (respond! exchange 200 json-content-type (encode (mcp/probe))))
    (finally
      (HttpExchange/.close exchange))))


(defn- handle-upload!
  "The file door: `PUT /upload/<session-id>/<name>` stages the request body
   as `name` in that session's upload directory and answers where it landed
   — the JVM's own absolute path, ready for `load-file`. Bytes arrive here
   rather than as a tool argument so that a file a client can send from its
   shell never has to pass through the model. Same origin policy as `/mcp`,
   and no wider a door: `eval` beside it already writes any file it likes.
   An upload is liveness, like a heartbeat, but never mints the session it
   names."
  [exchange {:keys [allowed-origins route]}]
  (try
    (cond
      (not (origin-allowed? exchange allowed-origins))
      (respond! exchange 403 "text/plain" "Forbidden origin")

      (not= "PUT" (HttpExchange/.getRequestMethod exchange))
      (respond! exchange 405 "text/plain" "Method not allowed")

      :else
      (let [[_ sid name] (re-matches #"/upload/([^/]+)/(.+)"
                           (URI/.getPath (HttpExchange/.getRequestURI exchange)))
            declared     (some-> (header exchange "Content-Length") parse-long)]
        (cond
          (nil? sid)
          (respond! exchange 400 "text/plain" "PUT /upload/<session-id>/<name>\n")

          ;; Refused before a byte is read when the client says how much is
          ;; coming; `store!` enforces the same bound on what actually arrives.
          (and declared (< upload/max-bytes declared))
          (respond! exchange 413 "text/plain"
            (str "Larger than the " upload/max-bytes " byte limit\n"))

          (and route (route exchange {:kind    :upload
                                      :session sid
                                      :peer    (InetSocketAddress/.getHostString
                                                 (HttpExchange/.getRemoteAddress exchange))})) nil

          :else
          ;; Heard from when the upload arrives and again when it is in:
          ;; its bytes may be a while coming.
          (do (session/refresh! sid)
            (let [stored (upload/store! sid name (HttpExchange/.getRequestBody exchange))]
              (session/refresh! sid)
              (respond! exchange 201 json-content-type (str (encode stored) "\n")))))))
    (catch ExceptionInfo e
      (respond! exchange (:status (ex-data e) 500) "text/plain" (str (ex-message e) "\n")))
    (catch IOException e
      (respond! exchange 409 "text/plain"
        (str (Class/.getSimpleName (class e)) ": " (ex-message e) "\n")))
    (finally
      (HttpExchange/.close exchange))))


(defn serve-tunnelled!
  "Serve an exchange that arrived through a gateway rather than on this
   server's socket (§15), by the handler its path names — the same
   handlers, at a `door` of the same origin policy, as a request made
   directly. The door's `:fleet` is what the instance that took the
   request off its gateway is to the fleet, for the sessions it opens and
   the name they are said to be on."
  [exchange door]
  (let [path (URI/.getPath (HttpExchange/.getRequestURI exchange))]
    (cond
      (str/starts-with? path "/upload/") (handle-upload! exchange door)
      (str/starts-with? path "/probe") (handle-probe! exchange door)
      :else (handle-exchange! exchange door))))


(defn- handler
  "A shell that delegates through a handler var: the reified instance is
   compiled once at `start!`, and logic inlined in its body is frozen until
   a context swap — a reload that redefines a var it calls through, by
   contrast, takes effect immediately (learned 2026-08-04). `door` is what
   the server it stands on was started with, `{:allowed-origins set,
   :route fn-or-nil, :fleet hooks-or-nil}`, and goes with every exchange
   it accepts for as long as one is being served — past the server's own
   stop."
  ^HttpHandler [delegate door]
  (reify HttpHandler
    (handle
      [_ exchange]
      (delegate exchange door))))


(defn start!
  "Bind and start. Returns the HttpServer.

   `wiring` is what this instance's role adds to the transport (§15), and
   never a host's options. `:route` is a gateway's say over each request
   before it is served here: called as `(route exchange request)` for each
   `/mcp` POST — `request` being `{:kind :mcp, :payload parsed, :body
   text, :modern? bool, :peer host}` — and each upload, `{:kind :upload,
   :session sid, :peer host}`, it answers truthy when it has answered the
   exchange itself, and the request is served here otherwise. `:contexts`
   are further doors, path → `(fn [exchange door])`. `:fleet` is what the
   instance is to a fleet (`session/fleet-hooks!`), made before the port
   opens and given to every request the server accepts: no request finds
   the endpoint without it, and none is served as an instance the JVM
   became later."
  (^HttpServer [opts] (start! opts nil))
  (^HttpServer [{:keys [port bind allowed-origins]} {:keys [route contexts fleet]}]
   ;; Everything that can fail on what it was given comes before there is
   ;; a server, and the server is made bound: one that has bound and never
   ;; started does not give its port back when stopped, and one made
   ;; unbound holds a timer thread and descriptors that nothing gives back
   ;; when its bind then fails.
   (let [door    {:allowed-origins (set allowed-origins) :route route :fleet fleet}
         doors   (merge contexts {"/mcp"    #'handle-exchange!
                                  "/probe"  #'handle-probe!
                                  "/upload" #'handle-upload!})
         _       (doseq [[path delegate] doors]
                   (when-not (and (string? path) (str/starts-with? path "/") (some? delegate))
                     (throw (IllegalArgumentException. (str "Not a door: " (pr-str path))))))
         address (InetSocketAddress. ^String bind (int port))
         ;; Asked of a plain socket first, which keeps nothing when it is
         ;; refused: the JDK's server keeps a descriptor for good when the
         ;; bind in its constructor fails (measured 2026-11-25).
         _       (with-open [probe (ServerSocket.)]
                   (ServerSocket/.bind probe address))
         server  (HttpServer/create address 0)]
     (doseq [[path delegate] doors]
       (HttpServer/.createContext server path (handler delegate door)))
     (doto server
       ;; The default executor runs every exchange serially on the dispatch
       ;; thread, which deadlocks on the second connection. Quiescent's own
       ;; executor rather than a fresh virtual one: handler threads then carry
       ;; the same classloader as every task thread, and a task constructed in
       ;; a handler is rooted, since the handler is not itself a task.
       (HttpServer/.setExecutor q.exec/virtual-executor)
       (HttpServer/.start)))))


(defn address
  "The address `server` is bound to."
  ^InetSocketAddress [server]
  (HttpServer/.getAddress server))


(defn stop!
  [server]
  (HttpServer/.stop server 0))
