(ns co.multiply.remontoire.api
  "Your toolkit in this running system — *the* namespace evaluated code
   reaches for. It is aliased as `__r` in every namespace your evals
   touch, so `__r/…` resolves wherever you navigate. The alias is for
   eval code only; never write it into committed source."
  (:require
    [clojure.java.io :as io]
    [clojure.repl :as crepl]
    [clojure.string :as str]
    [co.multiply.quiescent :as q]
    [co.multiply.remontoire.exception :as exception]
    [co.multiply.remontoire.fleet :as fleet]
    [co.multiply.remontoire.outline :as outline]
    [co.multiply.remontoire.registry :as registry]
    [co.multiply.remontoire.session :as session]
    [co.multiply.remontoire.tee :as tee]
    [co.multiply.remontoire.upload :as upload]
    [co.multiply.scoped :as sc])
  (:import
    [java.net URLEncoder]
    [java.nio.charset StandardCharsets]))


(defn- whoami
  "The caller's session id, read off the same dynamic rails output
   attribution rides."
  []
  (sc/ask session/*session* nil))


(defn- manual-text
  "The manual's prose for a session whose client does (`follows-tasks`)
   or does not follow MCP tasks (§11). Passages that differ are written
   both ways in `manual.md`, between `<!-- deadline -->`, `<!-- tasks -->` and
   `<!-- end -->` markers; the matching half is kept, markers dropped.
   Slurped per call, so a local edit is live at once."
  [follows-tasks]
  (str/replace (slurp (io/resource "co/multiply/remontoire/api/manual.md"))
    #"(?s)<!-- deadline -->\n(.*?)<!-- tasks -->\n(.*?)<!-- end -->\n"
    ;; A replacement fn's return is quoted by `replace` itself.
    (fn [[_ deadline tasks]] (if follows-tasks tasks deadline))))


(defn manual
  "The manual, in one call — read it before your first real eval. Prints
   the prose half: the conceptual model of this environment. Reading it
   marks this session as informed. Once per conversation is enough —
   servers sharing a build share a manual.

   Output shape:
   the API reference — this namespace's `outline` with full docstrings,
   publics only, live from the running build (§4). On a gateway, the
   `__r.gw` reference too, under `:gateway`."
  []
  (session/manual-read! (whoami))
  (println (manual-text (:tasks (session/client (whoami)))))
  (let [reference (fn [ns-sym]
                    (-> (outline/outline ns-sym {:include-docstrings true})
                      (update :vars #(filterv (complement :private) %))))]
    ;; A gateway's manual is this one and a passage more (§15): what it
    ;; has besides, never instead.
    (if (fleet/gateway?)
      (do (print (slurp (io/resource "co/multiply/remontoire/api/gateway.md")))
        (flush)
        (assoc (reference 'co.multiply.remontoire.api)
          :gateway (reference 'co.multiply.remontoire.api.gw)))
      (reference 'co.multiply.remontoire.api))))


(defn res
  "The task for eval `id`.

   Accepts:
   - `id`: a registry entry id, any session's.

   Deref for the value — safe to repeat — or compose: `(q/cancel (res 12))`
   cancels, handlers chain onto it. `(q/get-ex (res 12))` reads an
   exception as a value — failure or cancellation alike, nil otherwise;
   `catch` also reads a failure, but a *cancelled* entry passes
   cancellation through `catch` to whatever composes on it. Reading is
   delivery: it refreshes the entry and admits it to the evictable pool
   once settled.

   Output shape:
   Task ; Quiescent"
  [id]
  (registry/res id))


(defn evals
  "One map per live registry entry, oldest first. The registry is shared
   across every session on this JVM — attribution, not isolation: what
   you didn't make is labeled `:by`, never hidden, and `(res id)` reaches
   it all the same.

   Output shape:
   [{:id     Long
     :status Keyword  ; :running :done :failed :cancelled
     :peer   String
     :at     Inst
     :by     String}  ; owner's session id — only on entries you didn't mint
    …]"
  []
  (registry/evals))


(defn out
  "What eval `id` has printed so far, as lines — usable mid-run, since
   the capture fills as the work speaks.

   Accepts:
   - `id`: a registry entry id, any session's.

   Both streams, `*out*` and `*err*`, interleaved in arrival order, the
   pending unterminated line last — it is the progress line. Retention is
   the bank's 32 KiB tail; chars the cap dropped are announced as the
   first element, never silently absent. Reading takes nothing from it:
   the next read has it whole. A read *about* the entry, not of its
   result — it neither refreshes nor delivers. `(run! println (out id))`
   is the reading form, as with `file`.

   Output shape:
   [String …]"
  [id]
  (some-> (:bank (registry/entry id)) tee/lines))


(defn failure
  "The rendered failure of eval `id`: the exception chain and the
   interesting frames, the eval machinery's own subtracted — the same
   rendering a failed eval response carries.

   Accepts:
   - `id`: a registry entry id, any session's. Safe for any state — when
     `id` did not fail, says how it stands instead.

   A rendering, not the throwable — for programmatic access,
   `(q/get-ex (res id))` is the exception itself as a value. Reading a
   failure is delivery, like any `res`; being told how an entry that did
   not fail stands is not.

   Output shape:
   String"
  [id]
  ;; One look at the entry, and delivery last: once delivered it can be
  ;; evicted, and a second look might not find it.
  (let [{:keys [task baseline]} (registry/entry id)
        status (registry/status task)]
    (if (= :failed status)
      (let [rendering (exception/render
                        (exception/profile (q/get-ex task) (some-> baseline deref)))]
        (registry/touch! id)
        rendering)
      (str "Entry " id " is " (name status)))))


(defn sessions
  "Who is connected to this JVM: one map per live session, `:you` marking
   the caller's own row.

   Output shape:
   [{:sid     String
     :idle-s  Long    ; seconds since it last spoke
     :entries Long    ; registry entries it owns
     :client  String  ; name and version, when known
     :note    String  ; its introduce! line, when given
     :you     true}   ; present only on the caller's row
    …]"
  []
  (let [caller (whoami)
        counts (registry/owners)
        now    (System/currentTimeMillis)]
    (mapv (fn [{:keys [sid last-seen client note]}]
            (cond-> {:sid     sid
                     :idle-s  (quot (- now (or last-seen now)) 1000)
                     :entries (get counts sid 0)}
              client (assoc :client (str (get-in client [:clientInfo :name])
                                      " " (get-in client [:clientInfo :version])))
              note (assoc :note note)
              (= sid caller) (assoc :you true)))
      (session/roster))))


(defn introduce!
  "Describe this session on the roster — what it is for, in its own
   words: a commit message for a session, read by other tenants via
   `(sessions)`.

   Accepts:
   - `s`: the description — one line, present tense:
     \"debugging the payment retry storm\".

   Output shape:
   `s`, unchanged."
  [s]
  (session/note! (whoami) s)
  s)


(defn release!
  "Punctuation: mark the leg of work behind this session absorbed and
   evictable. Punctuate when a leg of work ends — the claims lapse now
   rather than at the 24 h silence expiry.

   Accepts:
   - `period`: default false, a comma — every settled, unread entry this
     session owns is released; running entries stay live concerns.
     true is a period — running entries are cancelled too, except the
     eval performing the release: punctuation ends the leg behind you,
     not the sentence being spoken.

   Output shape:
   {:released  [Long …]  ; absorbed
    :cancelled [Long …]} ; stopped — the report is the audit"
  ([] (release! false))
  ([period]
   (registry/release! (whoami) (boolean period) (sc/ask tee/*bank* nil))))


(defn- enter!
  "Furnish `ns-sym` and move there, announcing the move — the print rides
   the eval's own output capture, so the response says where you stand."
  [ns-sym]
  ;; An eval can outlive its session — released under it, or expired while
  ;; it ran on in a host namespace — and is then refused a scratch. Entered
  ;; as the object furnished, not by name: `in-ns` would create it anew if
  ;; the session ended in between.
  (let [sid (whoami)
        ns  (or (session/furnish-for! sid ns-sym)
              (throw (ex-info (str "Session " (pr-str sid) " has ended, and its scratch with it")
                       {:session sid})))]
    (set! *ns* ns)
    (println (str "switched to scratch namespace " ns-sym))
    ns))


(defn scratch!
  "Switch to a named scratch compartment of this session's own — a second
   scratch, so one exploration's defs don't collide with another's. Minted
   and wired like scratch itself on first use (`q` and the `q*` macros,
   `res`/`evals`, `__r`); re-entered as it stands thereafter: within a
   session, the same label always means the same compartment. Compartments
   die with the session, as scratch does.

   Accepts:
   - `label`: the compartment's name, yours to choose — one word:
     \"kbtest\". Omit to return to the session's main scratch.

   Output shape:
   Namespace — `*ns*` after the switch, which sticks like `in-ns`."
  ([] (enter! (session/scratch-ns-sym (whoami))))
  ([label] (enter! (session/scratch-sub-ns-sym (whoami) label))))


(defn scratches
  "This session's scratch family as it stands: the main scratch, then the
   compartments `scratch!` has minted, alphabetical.

   Output shape:
   [Symbol …]"
  []
  (session/scratch-nses (whoami)))


(defn retire-scratch!
  "Remove a scratch compartment — its defs are gone, and an eval somehow
   still running there fails loudly at its next form. Retiring the ground
   you stand on moves you back to the main scratch first. The main scratch
   itself is not retirable, and neither is anyone else's.

   Accepts:
   - `label`: the label `scratch!` was given, or the full namespace symbol
     as `scratches` lists it.

   Output shape:
   Symbol — the retired namespace's name; nil when no such compartment
   exists."
  [label]
  (let [home (session/scratch-ns-sym (whoami))
        sym  (if (String/.contains (str label) ".")
               (symbol (str label))
               (session/scratch-sub-ns-sym (whoami) label))]
    (when-not (String/.startsWith (str sym) (str home "."))
      (throw (ex-info (str sym " is not a scratch compartment of this session")
               {:ns sym :scratch home})))
    (when (some? (find-ns sym))
      (when (= sym (ns-name *ns*))
        (enter! home))
      (remove-ns sym)
      sym)))


(defn upload-url
  "Where to send a file so it reaches this JVM without passing through
   you: `curl -T <file> <url>` from your shell stages it under its own
   name, and the response names the path it landed at. Append a name to
   choose one; `/` in it nests.

   A best guess, printed as such: it is the address your client's latest
   request named, which a proxy or tunnel in between can make wrong.

   Output shape:
   String ; ends in `/`. nil when this session has made no request."
  []
  (let [sid (whoami)]
    (when-let [address (session/address sid)]
      (println (str "Best guess, from the address this session's last request named."
                 " If it does not answer, check the MCP config or ask the human."))
      (str address "/upload/"
        (str/replace (URLEncoder/encode ^String sid StandardCharsets/UTF_8) "+" "%20")
        "/"))))


(defn uploads
  "The files staged in this JVM's upload area, yours first — sent to
   `upload-url`, kept until their session ends. Attribution, not
   isolation, as with `evals`.

   A staged file is an ordinary file: `load-file` it, `slurp` it, move it
   to where it belongs or delete it — the listing reads the directory, so
   it follows whatever you do. Sending a name again replaces the file.

   Output shape:
   [{:name String  ; as sent, `/`-separated
     :path String  ; absolute, the JVM's own
     :size Long    ; bytes
     :at   Inst    ; last written
     :by   String} ; owner's session id — only on files you didn't send
    …]"
  []
  (let [caller (whoami)]
    (into []
      (mapcat (fn [[sid dir]]
                (cond->> (upload/staged dir)
                  (not= sid caller)
                  (map #(assoc % :by sid)))))
      (sort-by (fn [[sid]] [(not= sid caller) sid]) (session/upload-dirs)))))


(defn scoped-fn
  "`bound-fn*` for scope: capture the current scope, output attribution
   included.

   Accepts:
   - `f`: any fn.

   For work that escapes the task tree: raw threads, executor callbacks,
   futures launched from *inside* a nested task. Not needed for Quiescent
   tasks, which carry scope themselves, nor for a `future` launched from
   top-level eval code, which Clojure conveyance covers. See
   `co.multiply.scoped` for lower-level scope propagation utilities.

   Output shape:
   fn — `f`'s arguments, run under the captured scope."
  [f]
  (let [scope (sc/current-scope)]
    (fn [& args]
      (sc/with-scope scope (apply f args)))))


(defn nses
  "Browse all loaded namespaces.

   Accepts:
   - `match`: String or Symbol (both case-insensitive, can be partial, `*` a
              wildcard), or regex. Exact whole-segment matches first, then name
              hits, then docstring-only hits. Alphabetical within each tier.
   - `opts`: {:search-docstrings false} ; names only, default `true`.

   Returns loaded namespaces only, live in the system.

   Output shape:
   [Symbol …]"
  ([] (outline/nses nil))
  ([match] (outline/nses match))
  ([match opts] (outline/nses match opts)))


(defn vars
  "Global var search — \"where does that function live?\". Where `grep` guesses
   paths over the repo's text, this reads the JVM: every loaded namespace,
   dependency jars included, current after hot reloads.

   Accepts:
   - `match`: String or Symbol (case-insensitive, can be partial, `*` a wildcard),
              or regex. Exact-as-spelled first, after which `var?`, `->Var`, `*var*`
              are exact for \"var\", then name hits, then docstring-only hits.
              Within tiers: namespace, publics before privates, source line.
   - `opts`: {:search-docstrings false} ; names only, default `true`.

   Matches vars in loaded namespaces, live in the system.

   Examples:
   - `(__r/vars 'await)`: Anything containing \"await\"
   - `(__r/vars 'helpers/await)`: Scope to the \"helpers\" ns partial
   - `(__r/vars \"module*impl/handle*user\")`: Globs allow gaps in the matches
   - `(__r/vars \"module/\")`: All vars under any ns containing \"module\"
   - `(__r/vars #\"handle-\\w+\")`: Regex on the name
   - `(__r/vars #\"helpers[^/]*/await\")`: A regex with a `/` matches the whole
     qualified name

   Output shape:
   [{:ns         Symbol
     :name       Symbol
     :arglists   ([arg …] …) ; absent on non-fns
     :line       Long        ; when known
     :private    true        ; flags present only when true
     :macro      true
     :dynamic    true
     :dispatches [… …]       ; multimethods: the dispatch values
     :matched    [String …]} ; matching quote for docstring hits
    …]"
  ([match]
   (outline/vars match))
  ([match opts]
   (outline/vars match opts)))


(defn file
  "The source file of a namespace, as lines — the whole of what is
   *written*, comments and `(comment …)` blocks included, where `outline`
   shows what is *live*.

   Accepts:
   - `ns`: the designators `outline` takes.

   The 1-indexed `:line` of `outline`/`vars` entries indexes the lines:
   `(drop (dec line) (file ns))` starts reading at a var. Slice before
   returning on unfamiliar namespaces — files can be large. `(run! println …)`
   is the reading form, as with `out`. Throws for a namespace with no
   source file on the classpath.

   Output shape:
   [String …]"
  [ns]
  (outline/file ns))


(defn outline
  "A namespace at a glance: one entry per var, in source order, privates
   included and marked. Bare output is small enough for any namespace.

   Accepts:
   - `ns`: Symbol, String, an alias visible from the calling namespace, or the
     Namespace itself. Throws when it designates no loaded namespace.
   - `opts`: {:include-private false}   ; publics only.
             {:include-docstrings true} ; every docstring whole.
             {:match …}                 ; as `match` in `nses`/`vars`; keeps vars
                                        ; whose name or docstring matches.

   The view is the running system's own — after a hot reload it shows what is
   live, not what is on disk.

   Output shape:
   {:ns   Symbol
    :doc  String                    ; first sentence; whole with :include-docstrings
    :vars [{:name       Symbol
            :arglists   ([arg …] …) ; absent on non-fns
            :line       Long        ; when known
            :private    true        ; flags present only when true
            :macro      true
            :dynamic    true
            :dispatches [… …]       ; multimethods: the dispatch values
            :doc        String      ; with :include-docstrings
            :matched    [String …]} ; matching quote for docstring hits, under :match
           …]}"
  ([ns] (outline ns nil))
  ([ns opts] (outline/outline ns opts)))


(defmacro doc
  "Prints documentation for a var or special form given its name, or for
   a spec given a keyword.

   Accepts:
   - `name`: unquoted; resolves in the current namespace — qualify
     (`__r/failure`, `q/catch`) when in doubt. Unresolvable prints
     nothing rather than throwing.

   Output shape:
   nil — printed, not returned; the eval response carries it as output."
  [name]
  `(crepl/doc ~name))


(defmacro source
  "Prints the source of a var, given its name: what is *written*, where
   `outline` and `doc` show what is *live* — after a hot reload the two
   can differ.

   Accepts:
   - `name`: unquoted; resolves in the current namespace — qualify
     (`__r/failure`, `q/catch`) when in doubt. Needs the defining file on
     the classpath, which holds for anything shipped as source;
     otherwise, and for an unresolvable name, prints `Source not found`.

   Output shape:
   nil — printed, not returned; the eval response carries it as output."
  [name]
  `(crepl/source ~name))
