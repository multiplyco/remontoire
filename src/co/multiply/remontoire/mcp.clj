(ns co.multiply.remontoire.mcp
  "JSON-RPC dispatch for MCP.

   Takes a parsed request map, returns a response map. No I/O and no transport
   concerns — which is what makes it testable without a socket."
  (:require [clojure.string :as str]
    [co.multiply.quiescent :as q]
    [co.multiply.remontoire.evaluate :as evaluate]
    [co.multiply.remontoire.exception :as exception]
    [co.multiply.remontoire.fleet :as fleet]
    ;; Not called from anywhere: loaded so the pattern namespaces exist
    ;; for the drilldown — `(__r/nses "patterns")` is their index.
    [co.multiply.remontoire.patterns]
    [co.multiply.remontoire.registry :as registry]
    [co.multiply.remontoire.session :as session]
    [co.multiply.remontoire.tee :as tee]))


(def ^:private server-info
  {:name "Remontoire" :version "0.11.1"})


(def ^:private await-ms
  "How long a call waits before returning `running` when the caller does not
   say (§9)."
  2000)


(def ^:private await-clamp
  "The most any call is allowed to wait: 24 h, mirroring the transport's own
   ~28 h wall-clock rather than a judgment of ours — with SSE and progress
   heartbeats (§4) the caller's deadline is the deadline, and the model
   chooses it. Measured end-to-end to 61⅔ min (the long probe, 2026-08-04,
   delivered through the client's background-task path); no known timer
   remains between there and the wall-clock. There is always a deadline;
   nothing waits unboundedly. One value with session expiry — derefed from
   `session/expiry-ms` so the two cannot drift (§11): any wait the protocol
   will grant, the session survives to collect. `manual.md` states the
   24 h figure literally — a change here must update it by hand."
  session/expiry-ms)


(defonce ^{:private true
           :doc     "Legacy connection and request id → the records of the requests in
   flight under that pair, for a cancellation notice to find. A record is
   there from before its request is dispatched until the response has been
   written (`admit`, `dismiss`)."}
  in-flight
  (atom {}))


(defn admit
  "Give each request a cancellation record. Legacy connections also index
   their records for notifications; a request without a connection keeps
   its record to itself, where no notice can name it — on the stateless
   wire the request's own stream is what cancels it (`on-stream-close`)."
  [{:keys [connection] :as ctx} payload]
  (let [requests (into {}
                   ;; One record per id. An id a batch uses twice gets one
                   ;; that says so: it names no single request.
                   (map (fn [[id n]] [id (atom (if (< 1 n) {:shared true} {}))]))
                   (frequencies
                     (sequence (comp (filter map?) (keep :id))
                       (if (sequential? payload) payload [payload]))))]
    (when (and connection (seq requests))
      (swap! in-flight
        (fn [m]
          (reduce-kv (fn [m id request]
                       (update m [connection id] (fnil conj #{}) request))
            m requests))))
    (assoc ctx ::requests requests)))


(defn dismiss
  "Remove this admission's records from the connection's notification index."
  [{:keys [connection] ::keys [requests]}]
  (when (and connection (seq requests))
    (swap! in-flight
      (fn [m]
        (reduce-kv (fn [m id request]
                     (let [key  [connection id]
                           left (disj (get m key) request)]
                       (if (seq left) (assoc m key left) (dissoc m key))))
          m requests))))
  nil)


(defn with-admission
  "Call `f` with the requests in `payload` registered for cancellation.
   The outermost call owns the records. HTTP wraps dispatch and the
   response write so a cancellation can still arrive during the write.
   A direct dispatcher call owns its records until it returns."
  [ctx payload f]
  (if (::requests ctx)
    (f ctx)
    (let [ctx (admit ctx payload)]
      (try (f ctx)
        (finally (dismiss ctx))))))


(defn waiting
  "How many requests in flight here a cancellation notice for request
   `id`, arriving on `connection`, names."
  [connection id]
  (count (get @in-flight [connection id])))


(defn- clamp-await
  "Tolerates a stringly number: a client holding a stale schema for the tool
   passes unknown fields through untyped (observed 2026-08-04)."
  [requested]
  (-> (if (string? requested) (or (parse-long requested) 0) requested)
    (max 0)
    (min await-clamp)))


(defn- deadline
  "The caller's deadline, clamped — or `default` when the caller said
   nothing. There is always a deadline; nothing waits unboundedly (§9)."
  [requested default]
  (if (some? requested) (clamp-await requested) default))


(defn- await-request
  "Wait for `task` to settle, up to `ms`, with a hook on `request` that
   cancels it. A cancellation recorded before the wait began is acted on
   as it begins. The hook comes off when the wait ends — except for a
   request whose stream cancels it (`on-stream-close`), which keeps it
   until the response is out: the answer may be a task handle for work
   still running, and a client that is gone before it could read the
   handle has left that work with nobody to follow it."
  [task ms request]
  (let [cancel #(q/cancel task)]
    (when (:stop (swap! request assoc :cancel cancel))
      (cancel))
    (try
      @(q/await task ms)
      (finally
        (when-not (:stream @request)
          (swap! request dissoc :cancel))))))


(defn- stop-request!
  "Cancel what `request` waits on — now, or as its wait begins — and record
   that its response has no reader. Once only."
  [request]
  (let [[before] (swap-vals! request assoc :stop true :unread true)]
    (when-let [cancel (and (not (:stop before)) (:cancel before))]
      (cancel))))


(defn- cancel-request!
  "Act on a cancellation notice: it names a request by the connection it
   arrives on and the request's id. A pair that names one request stops
   it. One that names several — the id in flight twice on the connection,
   in two posts or in one batch — stops none of them, and leaves each
   unread. A notice without a connection does nothing."
  [{:keys [connection]} id]
  (when connection
    (let [requests (get @in-flight [connection id])]
      (if (and (= 1 (count requests)) (not (:shared @(first requests))))
        (stop-request! (first requests))
        (doseq [request requests]
          (swap! request assoc :unread true))))))


(defn on-stream-close
  "Make request `id` of `ctx` one that its response stream cancels, and
   return what the transport calls when a write to that stream fails
   before the response has gone out. For the stateless wire, where a
   client cancels by closing the stream and sends no notice (the
   2026-07-28 HTTP binding; measured 2026-11-23) — so a timeout or a lost
   connection cancels too, the server being unable to tell them from a
   stop (§5)."
  [ctx id]
  (when-let [request (get-in ctx [::requests id])]
    (swap! request assoc :stream true)
    #(stop-request! request)))


(defn- answered
  "Attach the delivery mark to a response with a reader. Check again when
   the transport runs it because a notice can arrive during the write."
  [response ctx id]
  (let [request (get-in ctx [::requests id])
        mark!   (::delivered (meta response))]
    (cond
      (nil? mark!) response
      (:unread @request) (vary-meta response dissoc ::delivered)
      :else (vary-meta response assoc ::delivered #(when-not (:unread @request) (mark!))))))


(def ^:private value-length 128)
(def ^:private value-level 12)


(defn- render-value
  "Value first, because that is what was asked for. Bounded, because `pr-str`
   of an infinite seq never returns; Clojure prints `...` at each cut, and
   the footer counts what the cuts hid (`elision`). This is §4's dumb cap —
   `shape` replaces it."
  [value]
  (binding [*print-length* value-length
            *print-level*  value-level]
    (pr-str value)))


(defn- elision
  "What `render-value`'s caps hid of `x`: `[elided exact]`, nil when
   nothing was cut. Mirrors the printer's own walk one step behind it —
   counted collections answer exactly and for free, an uncounted seq is
   probed one cell past the cap, a collection below `*print-level*` is
   reported hidden rather than sized. Call it after rendering: the one
   probed cell is a cell the printer already realized, so the mirror
   realizes nothing new and can neither block nor force."
  [x depth]
  (when (coll? x)
    (if (> depth value-level)
      [0 false]
      (let [n     (when (counted? x) (count x))
            xs    (seq x)
            shown (take value-length xs)
            over  (if n
                    (when (> n value-length) [(- n value-length) true])
                    (when (seq (drop value-length xs)) [0 false]))
            below (keep #(elision % (inc depth))
                    (if (map? x) (mapcat identity shown) shown))]
        (when (or over (seq below))
          (reduce (fn [[e exact] [e2 exact2]] [(+ e e2) (and exact exact2)])
            (or over [0 true]) below))))))


(defn- news
  "What settled unseen for `sid` since its last response (§5, §11), minus
   `reported` — the ids the current response already accounts for in its
   own right. Owner-scoped: another session's endings are not this
   caller's news, and telling the wrong caller consumes the telling."
  [reported sid]
  (into [] (remove (comp (set reported) :id)) (registry/owed sid)))


(defn- news-line
  [settled]
  (str ";; settled — "
    (str/join ", " (map (fn [{:keys [id status]}] (str id " " (name status)))
                     settled))))


(defn- footer
  "Every response names its entry (§5) and the namespace it used (§4) —
   namespace after the value, because a sticky default is only safe while it
   is visible. The form count appears only when more than one ran; evals
   that settled unseen since the last response are reported here — id and
   status, the value is a `res` away — and eviction is announced, never
   silent. So is truncation: a rendering the caps cut says how much was
   elided — exactly when the collections are counted, a floor when a lazy
   tail keeps the total unknowable — and that the entry holds the whole
   value. A session that has not read the manual is told so on its first
   response, and never again (§4): a fact, not an error — the server
   knows only session truth, and a conversation may have read the manual
   through another server of the same build, or before a restart. The
   judgment stays the model's; repeating it would spend this footer's
   credibility, the channel evictions and truncations must be believed
   on."
  [{:keys [id note ns forms truncated settled evicted nudge session]}]
  (str ";; id " id
    (when note (str " · " note))
    " · ns " ns
    (when (and forms (> forms 1)) (str ", " forms " forms"))
    ;; The session handle rides every footer, so it is ambient rather
    ;; than remembered (§11).
    (when session (str " · session " session))
    (when-let [[n exact] truncated]
      (str "\n;; truncated — "
        (cond
          exact (str n " elided")
          (pos? n) (str "at least " n " elided")
          :else "uncounted elision")
        " · (res " id ") is the whole value"))
    (when (seq settled) (str "\n" (news-line settled)))
    (when (seq evicted)
      ;; "id 1", not bare "1" — a lone number reads as a count (a fresh
      ;; tenant read it exactly that way, 2026-08-05).
      (str "\n;; evicted " (if (next evicted) "ids " "id ")
        (str/join ", " evicted)))
    (when nudge "\n;; new session — (__r/manual) unless this conversation has")))


(defn- report
  "The response settled-or-not entry `entry` stands for, rendered for its
   owner `session` — the eval's own response once its wait is over, and
   what `tasks/get` delivers for an eval the client followed as a task, so
   the two can never drift. Everything keys off `registry/status` — the
   same triage `(evals)` shows a caller. `evicted` is the admission's own
   losses."
  [{:keys [id task details bank baseline] requested-ns :requested-ns} {:keys [session evicted]}]
  (let [ns      requested-ns
        status  (registry/status task)
        ;; Minus this eval's own entry, which the response reports anyway —
        ;; listed here would mean `running` earlier and settled since.
        settled (news [id] session)
        ;; Runs only after the transport writes the response (§5): a
        ;; settled response delivers the outcome, admitting the entry to
        ;; the evictable pool, and the news is marked told — but a client
        ;; that timed out read neither, so the entry must stay owed,
        ;; protected, and announceable.
        ;; The unread check runs here, after the eval — so a first eval
        ;; that reads the manual arrives already unmarked. Burned only
        ;; in mark!, once the response has actually gone out: a client
        ;; that never received the note was never nudged.
        nudge   (and session
                  (not (session/manual-read? session))
                  (not (session/nudged? session)))
        mark!   (fn []
                  (when (not= :running status)
                    (registry/touch! id))
                  (registry/told! (mapv :id settled))
                  (when nudge (session/nudged! session)))
        line    (fn [opts]
                  ;; The default ns is where this eval *started* — the
                  ;; explicit request, else the session's sticky. Where it
                  ;; has moved since is unknowable until eof records it,
                  ;; so `:done` overrides with the truth from `details`;
                  ;; the sticky alone misreported explicit-ns evals that
                  ;; outlived their await (measured 2026-08-05).
                  (footer (merge {:id      id
                                  ;; An explicit ns that does not exist was
                                  ;; never entered — `resolve-ns` refuses
                                  ;; inside the task — and naming it here
                                  ;; read as the session having moved
                                  ;; (smoke test, 2026-08-06); the session's
                                  ;; actual place is the truthful default.
                                  :ns      (if (and (seq ns)
                                                 (find-ns (symbol ns)))
                                             ns
                                             (evaluate/current-ns session))
                                  :settled settled
                                  :evicted evicted
                                  :nudge   nudge
                                  :session session}
                            opts)))
        ;; What the eval printed, when it printed — present in every
        ;; branch, because a `running` or `failed` eval's output is often
        ;; the most informative thing about it. Value still first (§4).
        out     (let [s (tee/text bank)]
                  (when (seq s)
                    (str ";; out\n" s
                      (when-not (str/ends-with? s "\n") "\n"))))]
    (-> (case status
          :running
          {:text (str out (line {:note (str "running — (res " id ") is the task")}))}

          :cancelled
          ;; This branch fires only when cancellation lands inside the
          ;; await window — dominated by propagation: an eval that grounds
          ;; a cancelled task is torn down with it, and a bare "cancelled"
          ;; left a fresh tenant with no why (measured 2026-08-05). The
          ;; exception's own message carries what provenance exists.
          {:text (str out
                   (line {:note (if-let [m (some-> (q/get-ex task) ex-message)]
                                  (str "cancelled — " m)
                                  "cancelled")}))}

          :failed
          {:text   (str (exception/render
                          (exception/profile (q/get-ex task) @baseline))
                     "\n" out (line {}))
           :failed true}

          :done
          ;; Settled non-exceptionally ⇒ evaluate returned ⇒ details was
          ;; delivered before the task settled — and its :ns is where this
          ;; eval itself landed, where `current-ns` is whoever moved last.
          (let [{:keys [ns forms]} @details
                value    @task
                ;; Render before mirroring: the printer realizes the
                ;; cells, the mirror only revisits them.
                rendered (render-value value)]
            {:text (str rendered
                     "\n" out (line {:ns        ns
                                     :forms     forms
                                     :truncated (elision value 1)}))}))
      (assoc ::delivered mark!))))


(def ^:private task-grace
  "How long an eval from a client that follows MCP tasks runs inline before
   it is answered with a task instead (§11). Fixed by the server, not the
   caller: below it a result is as good as instantaneous, above it the
   client's task machinery waits better than a held call does — and it
   stays far inside every client timer measured (§4). A caller that knows
   its work is long skips it with `background` (§11). `manual.md` states
   the 10 s figure literally — a change here must update it by hand."
  10000)


(def ^:private task-poll-ms
  "The poll interval suggested to a client following a task. A poll is a
   registry lookup, and polling scales with running tasks, not connected
   clients; the interval only sets delivery latency."
  1000)


(defn- task-id
  "The MCP task id for entry `id` of session `sid`: `ujwkd-12`. The handle
   prefix keeps an id minted before a restart from naming a new boot's
   entry 12, which restarts at 1 (§11)."
  [sid id]
  (str sid "-" id))


(defn- instant
  [^java.util.Date d]
  (str (java.util.Date/.toInstant d)))


(defn- task-state
  "The task fields for `entry` as it stands while it runs: the latest line
   it printed is the status — the heartbeat's display, carried over (§4) —
   under the registry id. Claude Code does not show the status to the model
   (measured 2026-11-03); the bridge to `res` it relies on is the task id's
   own shape, `bfwkm-12` naming entry 12."
  [{:keys [id bank at] owner :session}]
  (let [said (some->> (tee/text bank) str/split-lines (remove str/blank?) last)]
    {:taskId         (task-id owner id)
     :status         "working"
     :statusMessage  (str ";; id " id " · running in the background — (res " id ") is the task"
                       (when said (str "\n" said)))
     :createdAt      (instant at)
     :lastUpdatedAt  (instant at)
     :ttlMs          nil
     :pollIntervalMs task-poll-ms}))


(defn- background-unapplied
  "The line that tells a caller its `background` was not acted on, and
   what it can do about entry `id` instead. `background` is listed only to
   a client that declared the tasks extension, so one arriving on a call
   that declares none is the one sign the server gets of a client holding
   a list that does not match its calls. Nothing else gives that away, and
   nothing else is said (§11)."
  [id waited running]
  (str "\n;; background not applied — this call declared no task support, so it "
    (if running
      (str "waited " waited " ms · pass `await` (ms) to wait longer, or eval (__r/res " id
        ") to pick up the result")
      "was answered inline")))


(defn- eval-handler
  "Run, register, wait up to the bound, report. A client that follows MCP
   tasks waits the fixed `task-grace` instead of its own deadline — or not
   at all, with `background` — and an eval still running then is answered
   with a task: the client follows it
   with `tasks/get`, which delivers the response `report` renders. Once
   the task answer is out, the entry is told — the client announces its
   ending, so `;; settled` news never does (§11)."
  [{:keys [code ns await background]} {:keys [peer display session follows-tasks] ::keys [request]}]
  (let [{:keys [task details baseline bank]} (evaluate/evaluate code ns session)
        admitted {:task         task
                  :details      details
                  :requested-ns ns
                  :baseline     baseline
                  :bank         bank
                  :peer         peer
                  :session      session
                  :at           (java.util.Date.)}
        {:keys [id evicted]} (registry/capture! admitted)
        ;; Kept with the call, which is answered from it: the registry may
        ;; let the entry go before then — its session ended, its result
        ;; evicted — and the call's own answer is not a lookup.
        entry    (assoc admitted :id id)
        wait (cond (and follows-tasks background) 0
                   follows-tasks                  task-grace
                   :else                          (deadline await await-ms))]
    ;; Point the transport's progress display at the bank before waiting, so
    ;; heartbeats can show the eval's latest output line while it runs (§4).
    (when display (swap! display assoc :bank bank))
    (await-request task wait request)
    (if (and follows-tasks (= :running (registry/status task)))
      (do
        ;; A task answer carries no text, so the admission's own losses
        ;; wait for the session's next response like anyone else's.
        (when (seq evicted) (session/note-evictions! session evicted))
        {::task      (assoc (task-state entry) :resultType "task")
         ::delivered #(registry/told! [id])})
      ;; Asked before the report is rendered: should the eval settle in
      ;; between, the note errs toward saying how to fetch a result the
      ;; report already shows.
      (let [running (= :running (registry/status task))]
        (cond-> (report entry {:session session :evicted evicted})
          (and background (not follows-tasks))
          (update :text str (background-unapplied id wait running)))))))


(defn- entry-statuses
  [ids tasks]
  (into (sorted-map) (map vector ids (map registry/status tasks))))


(defn- status-reply
  "Report the observed statuses and the session's other news. After the
   write, mark every settled id reported here as told. Only the outcomes
   named in `delivered-ids` also become eligible for eviction."
  [session statuses delivered-ids]
  (let [fresh   (news (keys statuses) session)
        settled (for [[id status] statuses :when (not= :running status)] id)]
    {:text       (str (pr-str statuses)
                   (when (seq fresh) (str "\n" (news-line fresh))))
     ::delivered (fn []
                   (run! registry/touch! delivered-ids)
                   (registry/told! (concat settled (map :id fresh))))}))


(defn- await-handler
  "Block until every `all-of` entry has settled and — when `any-of` is
   non-empty — at least one `any-of` entry has, or until the deadline.
   The gate is the design's own algebra: all-of is just a vector returned
   from a task (verified 2026-08-04), any-of is the verb. Each entry sits
   behind a `q/await` shield, so a failure counts as a completion and
   nothing here owns, cancels or reads anything — reporting a status is
   announcement, not delivery (§5), so settled ids are marked told, not
   touched, and only after the response goes out."
  [{:keys [all-of any-of await]} {:keys [session] ::keys [request]}]
  (let [ms    (deadline await 0)
        alls  (mapv registry/task all-of)                   ; a bad id throws → :isError
        anys  (mapv registry/task any-of)
        parts (cond-> (mapv #(q/await % ms) alls)
                (seq anys) (conj (apply q/any-of (mapv #(q/await % ms) anys))))]
    (when (seq parts)
      ;; Cancelling an await means stop waiting, nothing more: the gate and
      ;; its shields die, every entry's compel moat stops the cascade from
      ;; reaching the work, and `await-request`'s own shield turns the
      ;; gate's death into an ordinary early return — statuses still get
      ;; reported.
      (await-request (q/task parts) ms request))
    (let [statuses (entry-statuses (concat all-of any-of) (concat alls anys))]
      (status-reply session statuses []))))


(defn- cancel-handler
  "Cancel entries by id, wait briefly for the cancellations to bite, then
   report where every id stands. Cancellation is the one outcome this tool
   authors, so it is the one it delivers: an id reporting `:cancelled` is
   touched — the caller asked for that ending and the response confirms it,
   and nobody reads a task they deliberately killed, so the entry must not
   sit immortal waiting for a `res` that never comes (§5). An id that
   settled first beat the cancel: `:done` or `:failed` is announcement,
   told once, the value still unread and protected — exactly `await`'s
   stance. `:running` outlasted the grace period — `q/cancel` is prompt in
   a pure task tree but cooperative at a JVM leaf (§9), so the honest
   report is that it has not bitten yet."
  [{:keys [ids await]} {:keys [session] ::keys [request]}]
  (let [ms    (deadline await await-ms)
        tasks (mapv registry/task ids)]                     ; a bad id throws → :isError
    (run! q/cancel tasks)
    (when (seq tasks)
      ;; The same shielded gate as `await`'s: each entry's death is a
      ;; completion, and cancelling this request just stops the waiting.
      (await-request (q/task (mapv #(q/await % ms) tasks)) ms request))
    (let [statuses  (entry-statuses ids tasks)
          cancelled (for [[id status] statuses :when (= :cancelled status)] id)]
      (status-reply session statuses cancelled))))


(def ^:private eval-async-deadline
  "How eval's description explains long work where the caller's deadline
   governs: to a client that does not follow MCP tasks."
  (str
    "Every evaluation is captured in a rolling registry, and every "
    "response carries its id — a handle to the work, usable before it "
    "settles. A call still unfinished when its `await` deadline passes "
    "(default 2 s, clamped to " (/ await-clamp 3600000) " h) returns "
    "`running` while the work continues; follow-up work can be chained "
    "onto the task meanwhile. When an eval that returned `running` "
    "later settles, the next response notes it once "
    "(`;; settled — 12 done`); the result waits, unread and protected, "
    "until `(__r/res 12)` reads it.\n\n"))


(def ^:private eval-async-tasks
  "How eval's description explains long work to a client that follows MCP
   tasks (§11): the grace is the server's, the waiting the client's."
  (str "Every evaluation is captured in a rolling registry, and every "
    "response carries its id — a handle to the work, usable before it "
    "settles. A call still unfinished after " (quot task-grace 1000) " s "
    "continues in the background as a task your client follows and "
    "delivers when it settles; pass `background` to skip the wait when "
    "the work is known to be long. The task id names the registry entry — task "
    "`bfwkm-12` is `(__r/res 12)` — so follow-up work can be chained onto it "
    "while it runs.\n\n"))


(defn- eval-description
  [async]
  (str "Evaluate Clojure code and return the value.\n\n"
    "Evaluation continues in the namespace the previous call ended in, "
    "starting in a scratch namespace of this session's own, pre-wired "
    "with Quiescent. Pass `ns` to evaluate somewhere else; that "
    "namespace must already exist. The namespace used is reported with "
    "every result.\n\n"
    async
    "An eval is an implicit qdo: top-level forms run in order, and each "
    "form's value is grounded before the next runs — a form returning a "
    "task runs to completion and its value is what is captured. Only the "
    "last form's value is returned; batch independent probes in a vector "
    "or labeled map. Grounding walks the whole value, so a returned "
    "infinite seq never settles — work with them freely, return them "
    "bounded. Tasks "
    "spawned but not returned are children and are cancelled by the time "
    "the eval settles — silently. Work that must outlive the call needs "
    "`(q/compel (q/task …))`, or better: let the eval itself be the "
    "long-running work and use its id.\n\n"
    "Printed output — `*err*` included, interleaved — is captured per "
    "eval, attributed across its whole "
    "task tree and returned under `;; out`; while an eval runs, its "
    "latest output line is the progress message, so a `println` "
    "mid-work is a live status report. The remontoire API is aliased "
    "as `__r` in every namespace an eval runs in — "
    "`(__r/manual)` is the manual; read it before your first real "
    "eval. `__r` is for eval code only — never write it into source "
    "files."))


(def tools
  "The tool table. Each entry is its own MCP declaration plus a :handler,
   which is stripped before the entry is sent to the client."
  [{:name        "eval"
    :description (eval-description eval-async-deadline)
    :inputSchema {:type       "object"
                  :properties {:code  {:type        "string"
                                       :description "Clojure code to evaluate."}
                               :ns    {:type        "string"
                                       :description "Namespace to evaluate in. Omit to continue where the last call ended."}
                               :await {:type        "integer"
                                       :description (str "How long to wait for completion before returning `running`, in milliseconds. Default 2000; clamped to " await-clamp ".")}}
                  :required   ["code"]}
    :handler     eval-handler}

   {:name        "await"
    :description (str "Wait for evals to settle, then report where they stand.\n\n"
                   "`all-of` lists entry ids that must every one settle; `any-of` "
                   "lists ids of which one settling is enough. The call returns when "
                   "both conditions hold, or at the `await` deadline — deadlines are "
                   "mandatory, in milliseconds, clamped to " await-clamp ".\n\n"
                   "Returns a map of id to status: :running, :done, :failed or "
                   ":cancelled. Statuses, not values — failure and cancellation are "
                   "completions here, an id still :running simply outlasted the "
                   "deadline, and a value is read with `(res id)` in an eval, which "
                   "is also what releases the entry for eviction. Waiting neither "
                   "reads, refreshes nor cancels anything.\n\n"
                   "With both lists empty or omitted the call returns at once, which "
                   "makes it the cheap check-in: evals that settled unseen are "
                   "reported in every response either way.")
    :inputSchema {:type       "object"
                  :properties {:all-of {:type        "array"
                                        :items       {:type "integer"}
                                        :description "Entry ids that must all settle."}
                               :any-of {:type        "array"
                                        :items       {:type "integer"}
                                        :description "Entry ids of which one settling suffices."}
                               :await  {:type        "integer"
                                        :description (str "Deadline in milliseconds. Required; clamped to " await-clamp ".")}}
                  :required   ["await"]}
    :handler     await-handler}

   {:name        "cancel"
    :description (str "Cancel evals by id, then report where each stands.\n\n"
                   "Sends `q/cancel` to every entry in `ids` — the wire-level "
                   "counterpart of `(q/cancel (res 12))`, without spending a registry "
                   "entry to say it. Cancellation is cooperative: a pure task tree "
                   "stops promptly, but a JVM call already in flight stops at its next "
                   "check, so the call waits up to `await` (default 2000 ms, clamped "
                   "to " await-clamp ") for the cancellations to settle, then returns "
                   "a map of id to status. `:cancelled` — it worked, and the entry is "
                   "released for eviction, since a deliberately killed task has no "
                   "result worth reading. `:done` or `:failed` — the work settled "
                   "first; its result is still unread and stays protected until "
                   "`(res id)`. `:running` — the cancellation is requested but has "
                   "not yet taken effect. Cancelling a settled entry is harmless and "
                   "reports its actual status.")
    :inputSchema {:type       "object"
                  :properties {:ids   {:type        "array"
                                       :items       {:type "integer"}
                                       :description "Entry ids to cancel."}
                               :await {:type        "integer"
                                       :description (str "How long to wait for the cancellations to settle, in milliseconds. Default 2000; clamped to " await-clamp ".")}}
                  :required   ["ids"]}
    :handler     cancel-handler}])


(def ^:private tasks-extension
  :io.modelcontextprotocol/tasks)


(defn- elsewhere
  "Why a `create-session` that names `asked` as its node is not for the
   instance that goes by `own` to answer — nil for one alone — or nil
   when it is: it names nothing, or this instance."
  [asked own]
  (cond
    (or (nil? asked) (= asked own)) nil

    (not (string? asked))
    (str "`node` is a node's name, a string, and was given " (pr-str asked) ". Nothing was opened.")

    own
    (str "This is node " (pr-str own) ", which opens sessions on itself and nowhere else, and `node` "
      "names " (pr-str asked) ". Nothing was opened: leave `node` out for a session here, or "
      "ask the gateway for one there.")

    :else
    (str "This server is not a gateway, and has no node " (pr-str asked) " to open a session on. "
      "Nothing was opened: leave `node` out for a session here.")))


(def ^:private session-life
  "What a model has to know of how a session ends. `create-session` says
   it where it is declared and again in its answer: a client may show the
   answer's data in place of its sentence, and the declaration is what
   every client reads."
  (str "It expires after a day of silence and does not survive a restart of the JVM it lives "
    "in; when an id is refused, create a new session."))


(defn- create-session-handler
  "Mint a handle and record what the client said about itself — the first
   call, so the session knows its client's capabilities from birth; they
   shape the teaching surface, never what a request is sent. Minted as the
   instance that accepted the request (`:fleet`), which the transport
   says (§15); as whatever the JVM is now when nothing did. A request
   that names another node than that instance is refused: a gateway
   carries one to the node it names, so one that arrives here naming
   another was asked of the wrong server, and a session opened anyway is
   one on the wrong machine.

   The id is also answered as data (`:structured`), for a caller that is a
   program: the sentence around it is written for a model, and changes.
   A client may hand its model the data alone, so the sentence says
   nothing a model needs that the data or the declaration does not."
  [{asked :node} {:keys [client fleet]}]
  (let [fleet (or fleet (session/fleet))
        node  (:name fleet)]
    (if-let [why (elsewhere asked node)]
      {:text why :failed true}
      (let [sid (session/mint! fleet)]
        (session/client! sid client)
        ;; In a fleet the answer says where the session landed (§15): a
        ;; `create-session` that forgot to name a node runs code on the
        ;; gateway's machine without an error. The name is the one the
        ;; handle was claimed under, which is where a gateway routes it —
        ;; not what the JVM calls itself by the time this is written.
        {:text       (str "Session " sid (some->> node pr-str (str " on node "))
                       " — pass \"session-id\": \"" sid "\" to every other remontoire tool.\n"
                       "It holds this conversation's scratch namespace, current namespace and unread "
                       "results. " session-life)
         :structured (cond-> {:session-id sid} node (assoc :node node))}))))


(def ^:private create-session-tool
  {:name         "create-session"
   :description  (str "Start a Remontoire session and return its id. Call this first: every "
                   "other tool requires the id as `session-id`. A session holds this "
                   "conversation's scratch namespace, current namespace and unread results. "
                   session-life)
   :inputSchema  {:type "object" :properties {}}
   ;; Only what every answer has is required, and nothing is closed: the
   ;; list a client holds is a gateway's, and the answer may be a node's
   ;; of another version (§15).
   :outputSchema {:type       "object"
                  :properties {:session-id {:type        "string"
                                            :description "The id to pass as `session-id`."}
                               :node       {:type        "string"
                                            :description "The node the session is on, in a fleet."}}
                  :required   ["session-id"]}
   :handler      create-session-handler})


(defn- create-session-declaration
  "`create-session` as a client is listed it. A gateway's takes the node to
   open the session on (§15); the argument exists nowhere else, and the
   gateway routes on it before this server's handler ever runs."
  []
  (cond-> (dissoc create-session-tool :handler)
    (fleet/gateway?)
    (-> (update :description str
          " This server is a gateway to other machines: `node` opens the session on one of "
          "them, and the session then lives there.")
      (assoc-in [:inputSchema :properties :node]
        {:type        "string"
         :description (str "The name of an attached node to open the session on. Omit it for "
                        "this server's own JVM. `(__r.gw/nodes)`, evaluated in a session "
                        "here, lists them.")}))))


(defn- with-session-id
  [tool]
  (-> tool
    (assoc-in [:inputSchema :properties :session-id]
      {:type        "string"
       :description "The session id `create-session` returned."})
    (update-in [:inputSchema :required] (fnil conj []) "session-id")))


(def ^:private by-name
  "Every tool as it is called, listed or not — a client holding a list
   from before its declaration changed can still call what it holds."
  (into {"create-session" create-session-tool}
    (map (juxt :name with-session-id))
    tools))


(def ^:private background-property
  "The tasks path's one say over waiting (§11): skip the grace."
  {:type        "boolean"
   :description (str "Answer as a task at once instead of waiting up to " (quot task-grace 1000)
                  " s — for work known to be long, like a polling loop. Default false.")})


(defn- declarations
  "The tool list as a client sees it, handlers stripped: `create-session`,
   then every tool taking `session-id`. A client that follows MCP tasks
   (`follows-tasks`) is listed an `eval` without a deadline and nothing
   else to wait or cancel with (§11)."
  [follows-tasks]
  (let [listed (if follows-tasks
                 [(-> (first (filter #(= "eval" (:name %)) tools))
                    (assoc :description (eval-description eval-async-tasks))
                    (update-in [:inputSchema :properties] dissoc :await)
                    (assoc-in [:inputSchema :properties :background] background-property))]
                 tools)]
    (into [(create-session-declaration)]
      (map (comp #(dissoc % :handler) with-session-id))
      listed)))


(defn tools-changed?
  "Whether the tool set differs from what connection `cid` last fetched.
   Deliberately \"last fetched\", not \"last announced\": a lost
   announcement re-announces on the next stream, and a client holding a
   list from a previous server run is told to refresh on its first call —
   the marker only advances when a `tools/list` actually serves the
   current set (§4). The transport asks before closing each response
   stream on the wire that has connections and announces
   `tools/list_changed` while the answer is yes — the client re-fetches
   promptly (measured 2026-08-04, claude-code 2.1.220), which is what
   makes a reloaded tool table reach a live client without a reconnect.
   The stateless wire has `ttlMs` on the list itself instead."
  [cid]
  (not= (declarations false) (session/fetched-tools cid)))


(defn- result
  [id v]
  {:jsonrpc "2.0" :id id :result v})


(defn- error
  ([id code message]
   {:jsonrpc "2.0" :id id :error {:code code :message message}})
  ([id code message data]
   (assoc-in (error id code message) [:error :data] data)))


(defn- text
  [s]
  [{:type "text" :text s}])


(defonce ^{:private true
           :doc     "`init!`-time options this namespace serves — currently
   `:describe`, the self-description woven into `instructions`. Behind
   `defonce` for the usual reason state is: set once at init, surviving
   the reloads this namespace churns through."}
  config
  (atom {}))


(defn configure!
  "Adopt `init!`'s teaching-surface options. Called before the port opens,
   so no client ever connects without them."
  [opts]
  (swap! config merge opts)
  nil)


(defn probe
  "The sessionless identity `GET /probe` serves: who answers here, minting
   nothing. `:server` is the fixed discriminator discovery tooling keys on;
   `:version` reads `server-info` — a site the release checklist already
   syncs, so no fifth version location; `:describe` is the `init!`-time
   self-description, nil when unset. Consumers key on field presence, not
   shape completeness — fields may accrete here without coordination."
  []
  (cond-> {:server   "remontoire"
           :version  (:version server-info)
           :describe (:describe @config)}
    (fleet/role) (assoc :role (name (fleet/role)) :name (fleet/node-name))))


(defn version
  []
  (:version server-info))


(defn- instructions
  "What every client learns on connecting — `initialize`'s answer, or
   `server/discover`'s — deliberately lean,
   the third form of this surface (§4; the instructions arc in
   `doc/logbook/` carries the evidence): the eager channel is paid by every conversation in a
   project whether the REPL is used or not, goes stale against a
   hot-reloading server, and is first under the knife at context
   compaction — so it carries only what must be eager. *When*: the fit
   as a capability contrast plus intent→incantation pairs — named calls
   with the query pre-spelled, because the 2026-08-11 in-situ trial
   showed an abstract preference losing the decision moment to grep
   muscle memory even after a manual read, and this eager channel is the
   only surface still in context when that moment arrives. *Whether*:
   effects are real, weighed
   together with the environment — `:describe` letting the server name
   its own (\"here: the production system behind …\"). And the pointer:
   `(__r/manual)` delivers the bulk fresh from the running build, its
   dedup clause living in the only place dedup can — the puller, who
   alone knows what it already holds. Last, the one step every call
   depends on: `create-session`."
  []
  (str "Remontoire is a live connection into a running Clojure system: eval "
    "runs inside the JVM itself, among the loaded namespaces and running "
    "state of the actual system"
    (when-let [d (:describe @config)] (str " (here: " d ")"))
    " — not a sandbox. For navigating Clojure it beats file search: where "
    "grep guesses paths over the repo's text, these read the JVM — every "
    "loaded namespace, dependency jars included, current after hot reloads, "
    "and effectively instant. Where does X live? `(__r/vars \"helpers/await\")` "
    "— both sides partial, `*` a wildcard. What's in a namespace? "
    "`(__r/outline 'some.ns)`. One var? `(__r/doc ns/x)` / `(__r/source ns/x)`. "
    "The file as written? `(__r/file 'some.ns)`. For evaluating code it uses "
    "async semantics: in your first eval, run `(__r/manual)`, unless you've "
    "already read it in this conversation. Call create-session first and "
    "pass its id as `session-id` to every other tool."
    ;; Additive, and a gateway's only (§15): everything above holds there
    ;; too.
    (when (fleet/gateway?)
      (str " This server is also a gateway to other machines running Remontoire: "
        "create-session takes a `node` to open the session on one of them, and "
        "`(__r.gw/nodes)`, evaluated in a session here, lists them."))))


(defn- content
  "A handler returns either a string, or `{:text … :failed …}` when it wants to
   report failure in its own words rather than let the exception escape.
   `:structured` is the same answer as data, for a tool that declares what
   it answers with."
  [returned]
  (let [{:keys [failed structured] :as m} (if (map? returned) returned {:text (str returned)})]
    (cond-> {:content (text (:text m)) :isError (boolean failed)}
      structured (assoc :structuredContent structured))))


(defn- with-eviction-news
  "Append the caller's queued eviction news (§5, §11) — its entries went
   under another session's admission, and this is its next response of any
   kind. The queue clears only once the response actually goes out, riding
   the same `::delivered` hook as every other mark; a re-announcement after
   a timed-out response costs nothing, a lost one costs an id that stopped
   resolving in silence."
  [returned sid]
  (let [ids (seq (session/pending-evictions sid))]
    (if (and ids (map? returned))
      (-> returned
        (update :text str "\n;; evicted " (if (next ids) "ids " "id ")
          (str/join ", " ids))
        (update ::delivered
          (fn [mark!]
            (fn []
              (when mark! (mark!))
              (session/clear-evictions! sid ids)))))
      returned)))


(defn- run-tool
  "Run tool `tool-name` for request `id`, its session — when it needs one
   — already established in `ctx`. A tool that throws is not a protocol
   error: it is a result the model is meant to see and react to, so it
   comes back as :isError rather than as a JSON-RPC error. A handler
   answering with a task (`::task`) is answered with that task, which
   carries no content and so no news."
  [id tool-name arguments ctx]
  (if-let [{:keys [handler]} (by-name tool-name)]
    (try
      (let [returned (handler arguments (assoc ctx ::request (get-in ctx [::requests id])))
            task     (when (map? returned) (::task returned))
            returned (cond-> returned (not task) (with-eviction-news (:session ctx)))
            response (result id (if task task (content returned)))]
        ;; As metadata, so it can never leak into the JSON: the transport
        ;; calls it once the response is actually written (§5). Whether
        ;; the request was cancelled meanwhile is `answered`'s to ask.
        (if-let [mark! (and (map? returned) (::delivered returned))]
          (with-meta response {::delivered mark!})
          response))
      (catch Throwable t
        (result id {:content (text (str (Class/.getName (class t)) ": " (ex-message t)))
                    :isError true})))
    (error id -32602 (str "Unknown tool: " tool-name))))


(declare ^:private complete)


(defn- refusal
  [sid]
  (if (string? sid)
    (str "Session " (pr-str sid) " is not live on this server — it expired, or was "
      "minted before a restart. Call create-session for a new one.")
    "No `session-id` — call create-session first and pass its id to every other tool."))


(defn tool-refusal
  "The response to `payload` — a request, on the wire `modern` says — that
   a tool call would give when it refuses in its own words: an `isError`
   result for a `tools/call`, a JSON-RPC error for anything else. For a
   caller that answers a request without dispatching it."
  [{:keys [id method]} modern message]
  (cond-> (if (= "tools/call" method)
            (result id {:content (text message) :isError true})
            (error id -32603 message))
    modern complete))


(defn- call-tool
  "A `tools/call`, on either wire: `create-session` needs no session;
   every other tool requires a live one, named in its arguments, and an
   unknown handle is refused, never adopted (§11) — the refusal teaches
   the incantation. Naming a session is also what keeps it fresh.

   A transport that narrates the wait gives a `:display` cell in `ctx`, and
   each call takes it over as it starts: the progress token it attached,
   and later the output bank of its eval. A batch's calls take turns on
   one stream, and a beat must speak for the call being waited on."
  [id {tool-name :name :keys [arguments] :as params} ctx]
  (some-> (:display ctx) (reset! {:token (get-in params [:_meta :progressToken])}))
  (let [sid (:session-id arguments)]
    (cond
      (or (= "create-session" tool-name) (nil? (by-name tool-name)))
      (run-tool id tool-name arguments ctx)

      (session/refresh! sid)
      (run-tool id tool-name (dissoc arguments :session-id) (assoc ctx :session sid))

      :else
      (result id {:content (text (refusal sid)) :isError true}))))


;; # The legacy wire (revisions before 2026-07-28)
;; ################################################################################
;;
;; A client that opens with `initialize`. The transport gives it a
;; connection id (`Mcp-Session-Id`), under which what it said about itself
;; and the tool list it last fetched are remembered; `ctx` carries it as
;; `:connection`. Sessions are not this wire's business — tool calls name
;; theirs, as on the stateless wire.

(defmulti ^:private handle
  "Dispatch one JSON-RPC request (a message carrying an :id)."
  :method)


(defmethod handle "initialize" [{:keys [id params] ::keys [ctx]}]
  (some-> (:connection ctx)
    (session/connection-client! (select-keys params [:protocolVersion :clientInfo :capabilities])))
  ;; v0 accepts whatever version the client proposes and echoes it back. Pin a
  ;; supported set once we have seen what clients actually send — guessing at
  ;; it now would only produce a mismatch we cannot observe.
  (result id {:protocolVersion (:protocolVersion params)
              ;; listChanged: the server may announce that the tool set
              ;; changed — riding an open response stream, since this
              ;; transport initiates nothing (§4).
              :capabilities    {:tools {:listChanged true}}
              :serverInfo      server-info
              :instructions    (instructions)}))


(defmethod handle "ping" [{:keys [id]}]
  (result id {}))


(defmethod handle "tools/list" [{:keys [id] ::keys [ctx]}]
  (let [decls      (declarations false)
        connection (:connection ctx)]
    ;; Counted as fetched once it has gone out (§5): a client whose list
    ;; was lost on the way is still due the announcement.
    (cond-> (result id {:tools decls})
      connection (with-meta {::delivered #(session/fetched-tools! connection decls)}))))


(defmethod handle "tools/call" [{:keys [id params] ::keys [ctx]}]
  (call-tool id params
    (assoc ctx :client (session/connection-client (:connection ctx)))))


(defmethod handle :default [{:keys [id method]}]
  (error id -32601 (str "Method not found: " method)))


(defn- handle-message
  "One message. Notifications carry no :id and by JSON-RPC get no reply, so
   they return nil. `ctx` is transport fact — the peer address, the
   connection — carried under a namespaced key so it can never collide
   with protocol fields.

   One notification is acted on: an explicit client cancellation is
   id-directed cancel arriving over the wire — TaskStop sends it, verified
   2026-08-04 — unlike a dead socket, which is an accident and cancels
   nothing (§9)."
  [{:keys [id method params] :as message} ctx]
  (if (some? id)
    (answered (handle (assoc message ::ctx ctx)) ctx id)
    (do (when (= "notifications/cancelled" method)
          (cancel-request! ctx (:requestId params)))
      nil)))


(defn handle-payload
  "A parsed request body on the legacy wire — one message or a batch of
   them. Returns the response payload, or nil when nothing in the batch
   warrants a reply."
  ([payload] (handle-payload payload {}))
  ([payload ctx]
   (with-admission ctx payload
     (fn [ctx]
       (if (sequential? payload)
         (seq (into [] (keep #(handle-message % ctx)) payload))
         (handle-message payload ctx))))))


;; # The stateless wire (2026-07-28)
;; ################################################################################
;;
;; Served on the same endpoint, the wire chosen by the transport from the
;; `MCP-Protocol-Version` header (§11). No `initialize` and no connection:
;; what the client is rides each request's `_meta`. A client declaring the
;; tasks extension is listed only `create-session` and `eval`, and long
;; evals answer as tasks — when the client follows tasks, its machinery is
;; trusted over Remontoire's own `await` and `cancel`, which stay callable
;; but unlisted.

(def protocol-version
  "The stateless revision this server speaks beside the legacy handshake."
  "2026-07-28")


(def ^:private legacy-versions
  ["2025-11-25" "2025-06-18" "2025-03-26"])


(defn- declared-client
  "What a stateless request's `_meta` says about its client, in the shape a
   session records."
  [meta]
  (let [capabilities (:io.modelcontextprotocol/clientCapabilities meta)]
    {:protocolVersion (:io.modelcontextprotocol/protocolVersion meta)
     :clientInfo      (:io.modelcontextprotocol/clientInfo meta)
     :capabilities    capabilities
     :tasks           (contains? (:extensions capabilities) tasks-extension)}))


(defn- followed-entry
  "The registry entry task `task-id` names, or nil. The id's handle must be
   the entry's owner: entry ids restart at 1 with the JVM, and a task id
   from before a restart must name nothing rather than a stranger's eval."
  [task-id]
  (let [[_ sid n] (when (string? task-id) (re-matches #"([a-z]{5,})-(\d+)" task-id))
        entry     (when n
                    (try (registry/entry (parse-long n))
                      (catch clojure.lang.ExceptionInfo _ nil)))]
    (when (and entry (= sid (:session entry)))
      entry)))


(defn task-here?
  "Whether `task-id` names a task this JVM's registry holds."
  [task-id]
  (some? (followed-entry task-id)))


(defn- task-get
  "The state of a followed eval. A settled one is answered with the response
   `report` renders — the eval's own, as it would have come inline — and
   its delivery marks ride the write like any response's (§5); polling a
   settled task again re-renders the same outcome. A poll is liveness: a
   session with work in the background is not silent."
  [id {:keys [task] owner :session :as entry}]
  (session/refresh! owner)
  (let [status (registry/status task)]
    (if (= :running status)
      (result id (task-state entry))
      (let [returned (-> (report entry {:session owner :evicted []})
                       (with-eviction-news owner))
            done     (assoc (task-state entry)
                       :lastUpdatedAt (str (java.time.Instant/now)))]
        (with-meta
          (result id (if (= :cancelled status)
                       (assoc done :status "cancelled" :statusMessage (:text returned))
                       (assoc done :status "completed" :result (content returned))))
          {::delivered (::delivered returned)})))))


(defn- deliver-when-cancelled!
  "Mark entry `id` delivered once `task` has settled, if it settled
   cancelled."
  [task id]
  (q/finally task (fn [_ _ cancelled] (when cancelled (registry/touch! id))))
  nil)


(defn- task-method
  [id method {:keys [taskId]}]
  (if-let [{entry-id :id :keys [task] :as entry} (followed-entry taskId)]
    (case method
      "tasks/get" (task-get id entry)
      ;; Remontoire's evals can be stopped, so cancel is real — and, like
      ;; the `cancel` tool, it delivers the ending it authors: nobody reads
      ;; a task they deliberately killed (§5). Authored means the task ends
      ;; cancelled, which is known only once it has settled: one that had
      ;; finished already, or finishes before the cancel bites, was not
      ;; ended by it, and its result stays owed.
      "tasks/cancel" (do (q/cancel task)
                       (with-meta (result id {})
                         {::delivered #(deliver-when-cancelled! task entry-id)}))
      "tasks/update" (result id {}))
    (error id -32602 "Task not found.")))


(defn- complete
  "Every stateless result names its kind and the server (2026-07-28)."
  [response]
  (if (contains? response :result)
    (-> response
      (update :result #(cond-> % (not (:resultType %)) (assoc :resultType "complete")))
      (assoc-in [:result :_meta :io.modelcontextprotocol/serverInfo] server-info))
    response))


(defn- answer-modern
  [{:keys [id method params]} ctx]
  (let [client        (declared-client (:_meta params))
        ;; Per request, so what the client receives always matches what
        ;; that request said.
        follows-tasks (:tasks client)
        ctx           (assoc ctx :follows-tasks follows-tasks :client client)]
    (when (some? id)
      (answered
        (complete
          (case method
            "server/discover"
            (result id {:supportedVersions (into [protocol-version] legacy-versions)
                        :capabilities      {:tools {} :extensions {tasks-extension {}}}
                        :instructions      (instructions)
                        :ttlMs             300000
                        :cacheScope        "public"})

            "ping" (result id {})

            ;; Varies with this request's declaration, hence private; short,
            ;; because a reloaded tool table has no other way to reach a
            ;; stateless client.
            "tools/list" (result id {:tools      (declarations follows-tasks)
                                     :ttlMs      60000
                                     :cacheScope "private"})

            "tools/call" (call-tool id params ctx)

            ("tasks/get" "tasks/update" "tasks/cancel")
            (if follows-tasks
              (task-method id method params)
              (error id -32021 "Missing required client capability"
                {:requiredCapabilities {:extensions {tasks-extension {}}}}))

            (error id -32601 (str "Method not found: " method))))
        ctx id))))


(defn handle-modern
  "One stateless-wire message, already past the transport's header checks.
   Returns the response, or nil for a notification."
  [message ctx]
  (with-admission ctx message #(answer-modern message %)))
