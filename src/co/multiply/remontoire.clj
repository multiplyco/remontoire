(ns co.multiply.remontoire
  "Public entry point. Inert until `init!`."
  (:require
    [co.multiply.remontoire.fleet :as fleet]
    [co.multiply.remontoire.gateway :as gateway]
    [co.multiply.remontoire.http :as http]
    [co.multiply.remontoire.mcp :as mcp]
    [co.multiply.remontoire.node :as node]
    [co.multiply.remontoire.registry :as registry]
    [co.multiply.remontoire.session :as session]
    [co.multiply.remontoire.tee :as tee])
  (:import
    [java.net InetAddress InetSocketAddress URI]))


(def ^:private defaults
  {:port            7888
   ;; Loopback while bringing the connection up. Tailnet binding — the first
   ;; interface address in 100.64.0.0/10 — belongs here once there is
   ;; something worth reaching remotely (doc/design §4).
   :bind            "127.0.0.1"
   :allowed-origins #{}
   ;; Settled, delivered registry entries retained (§5); raise it if results
   ;; you reach back for report evicted.
   :capacity        registry/default-capacity
   ;; The server's self-description, woven into the connect-time intro so
   ;; the environment names itself in its own voice — e.g. "the production
   ;; system behind example.com" (§4). nil stays silent.
   :describe        nil
   ;; An instance among others (§15), neither by default. A gateway is the
   ;; one address a fleet is reached through; a node attaches to the
   ;; gateway at `:attach` — its base address, "http://host:port" — and
   ;; stays reachable directly as well. `:name` is its identity among the
   ;; fleet, and all the fleet knows it by: whatever attaches under a name
   ;; is that node, as a var's name stays while its value changes. The
   ;; machine's hostname unless given, which is a default and no more —
   ;; give one wherever the hostname is not the identity meant, as for
   ;; each of several JVMs on one machine.
   :gateway         false
   :attach          nil
   :name            nil})


;; Its own defonce so that reloading this namespace does not orphan a bound
;; port — the same property the registry's state gets from a namespace of
;; its own.
(defonce ^:private running (atom nil))


(defn- announce
  "Say `words` on `*out*`, best effort: the endpoint has started or stopped
   whether or not there is anyone to tell."
  [& words]
  (try (apply println words)
    (catch Exception _ nil)))


(defn- url
  "Where an endpoint bound to `address` answers. Built from the address
   the server holds, never from what was asked for: `127.1` and `[::1]`
   both bind, and a literal address always makes a URL."
  [^InetSocketAddress address]
  (str (URI. "http" nil
         (InetAddress/.getHostAddress (InetSocketAddress/.getAddress address))
         (InetSocketAddress/.getPort address)
         "/mcp" nil nil)))


(defn- as-spelled-now
  "`opts` with the gateway option under its name. 0.11.0 spelled it
   `:gateway?`, and a host written for that release is still a gateway:
   the old key is read where the new one is not given, and is in nothing
   kept or reported."
  [opts]
  (cond-> (dissoc opts :gateway?)
    (and (contains? opts :gateway?) (not (contains? opts :gateway)))
    (assoc :gateway (:gateway? opts))))


(defn- role-of
  "What `opts` make of this instance among others (§15): `:gateway`,
   `:node`, or nil for an instance alone."
  [{:keys [attach] :as opts}]
  (cond
    (and (:gateway opts) attach)
    (throw (ex-info "An instance is a gateway or attaches to one, not both"
             (select-keys opts [:gateway :attach])))
    (:gateway opts) :gateway
    attach :node))


(defn- adopt!
  "Apply `opts` to the host — the registry's capacity, the server's
   description, the `role` and name it has among a fleet, the tees at the
   roots of `*out*` and `*err*` — and return a function that puts back
   what was there. A bad option throws with nothing changed."
  [role {:keys [capacity] :as opts}]
  (let [capacity-was (registry/capacity)
        describe-was (:describe (mcp/probe))
        role-was     (fleet/role)
        name-was     (fleet/node-name)]
    ;; First, because it is the one that refuses a value.
    (registry/capacity! capacity)
    (fleet/configure! role (:name opts))
    (mcp/configure! (select-keys opts [:describe]))
    ;; Root `*out*` tee for output attribution (§11) — install is part of
    ;; init, so inert-until-init covers the root swap too.
    (let [installed (tee/install!)]
      (fn []
        (when installed (tee/uninstall!))
        (mcp/configure! {:describe describe-was})
        (fleet/configure! role-was name-was)
        (registry/capacity! capacity-was)))))


(defn- endpoint
  "What is kept, and reported, of a started `server`: the address it got,
   which is not the one asked for when the port was 0 or the host a name."
  [server opts]
  (let [address (http/address server)]
    {:server server
     :url    (url address)
     :opts   (-> opts (dissoc :allowed-origins) (assoc :port (InetSocketAddress/.getPort address)))}))


;; The run of an instance alone that this JVM is in, as the flag its claim
;; reads: false while it lasts, true for good once it has ended. nil when
;; the JVM is in none.
(defonce ^:private alone (atom nil))


(defn- stand-alone!
  "Be an instance alone (§15) until `stand-down!`, and return what the
   transport is to be started with, `{:fleet hooks}`: the claim of the run
   that starts here. It gives out any handle while the run lasts, and
   makes no session once it has ended — asked and taken in one step with
   the ending, so nothing is opened on it after `stop!` has returned. What
   answers for the JVM's sessions by then, a gateway perhaps with routes
   of its own, was not asked."
  []
  (let [ended  (atom false)
        hooks  {:claim (fn [handle take!]
                         (locking ended
                           (when @ended
                             (throw (ex-info (str "The endpoint this request was sent to has stopped. "
                                               "Nothing was opened.")
                                      {:handle handle})))
                           (take!)
                           true))}]
    (reset! alone ended)
    (session/fleet-hooks! hooks)
    {:fleet hooks}))


(defn- stand-down!
  "End the run of an instance alone. Safe when there is none."
  []
  (session/fleet-hooks! nil)
  (when-let [ended (first (reset-vals! alone nil))]
    (locking ended
      (reset! ended true)))
  nil)


(defn- enlist!
  "Take up `role` (§15), and return what the transport is to be started
   with. Before the port opens: a server carries what its instance is —
   the claim its sessions are made on, and for a gateway the router and
   the door for nodes of the run it was started for — from the moment
   it is made, so that no request is served as anything else, whenever it
   arrived."
  [role opts]
  (case role
    :gateway (gateway/start!)
    :node (node/start! opts)
    nil (stand-alone!)))


(defn- delist!
  "Give up `role`. Safe when it was never taken up."
  [role]
  (case role
    :gateway (gateway/stop!)
    :node (node/stop!)
    nil (stand-down!)))


(defn- close!
  "Close `server`'s port, as an instance of `role`. A gateway's run ends
   first (`gateway/end!`): closing its port lets every node go, which
   is the gateway stopping, and no change to its fleet for anyone waiting
   on one."
  [role server]
  (when (= :gateway role) (gateway/end!))
  (http/stop! server))


(defn init!
  "Start the MCP endpoint. Idempotent: a second call returns the running one
   rather than binding another, whatever options it is given; `stop!`
   first to change them. A start that fails — a bad option, the port
   taken — throws and leaves the host as it was.

   Accepts:
   opts — optional map:
     :port            Long, default 7888. 0 takes any free port.
     :bind            String, the interface to bind. Default \"127.0.0.1\".
     :allowed-origins Set of browser `Origin` values accepted. Default
                      #{}, which refuses every browser.
     :capacity        Long, settled and delivered registry entries
                      retained. Default 20.
     :describe        String, the server's self-description, for the
                      connect-time intro. Default nil.
     :gateway         Boolean, be the one address a fleet is reached
                      through. Default false.
     :attach          String, a gateway's base address,
                      \"http://host:port\", to attach to as a node of its
                      fleet. Not together with `:gateway`.
     :name            String, this instance's identity among a fleet.
                      Default the hostname. Read only with `:gateway` or
                      `:attach`.

   Output shape:
   {:url  String  ; where the endpoint answers
    :opts Map}    ; the options in effect, `:port` the one it got"
  ([] (init! {}))
  ([opts]
   (locking running
     (-> (or @running
           (let [opts   (merge defaults (as-spelled-now opts))
                 role   (role-of opts)
                 opts   (cond-> opts role (update :name #(or % (fleet/default-name))))
                 ;; Before the port opens, so no request ever sees the
                 ;; default when an override was given.
                 undo!  (adopt! role opts)
                 ;; Nothing runs when this fails, so `stop!` has nothing to
                 ;; undo: what was adopted goes back here.
                 server (try (http/start! opts (enlist! role opts))
                          (catch Throwable t
                            (delist! role)
                            (undo!)
                            (throw t)))
                 ;; The same goes for a failure once it answers, which must
                 ;; not leave an endpoint that `stop!` knows nothing of. A
                 ;; node dials only now: what the gateway sends it is
                 ;; served like anything that arrives at its own port.
                 info   (try (let [info (endpoint server opts)]
                               (when (= :node role) (node/attach!))
                               info)
                          (catch Throwable t
                            (close! role server)
                            (delist! role)
                            (undo!)
                            (throw t)))]
             (reset! running info)
             (announce "remontoire listening on"
               (str (:url info)
                 (case role
                   :gateway (str " — a gateway, as " (pr-str (:name opts)))
                   :node (str " — a node of " (:attach opts) " as " (pr-str (:name opts)))
                   nil)))
             info))
       (dissoc :server)))))


(defn stop!
  "Release the endpoint. Safe to call when not running."
  []
  (locking running
    (when-let [{:keys [server url]} @running]
      ;; The port, before the role is given up: nothing new arrives for
      ;; it.
      (close! (fleet/role) server)
      (delist! (fleet/role))
      (fleet/configure! nil nil)
      (tee/uninstall!)
      (reset! running nil)
      (announce "remontoire stopped" url)
      :stopped)))


(defn capacity!
  "Retain `n` settled, delivered registry entries (§5). Adjustable mid-run;
   `init!`'s `:capacity` is the durable setting. Raising widens the pool
   immediately. Lowering evicts nothing by itself: the excess goes at the
   next admission, so a too-hasty reduction can still be undone before
   anything is lost, and eviction stays announced where it always is — in a
   response footer."
  [n]
  ;; Under `init!`'s lock: a start that fails puts the old capacity back,
  ;; and must not put it back over one set here meanwhile.
  (locking running
    (registry/capacity! n)))


(defn status
  "The running endpoint as `init!` returned it, nil when there is none."
  []
  (some-> @running (dissoc :server)))


(comment

  (init! {:describe "A Remontoire REPL to the Remontoire project itself"})
  (stop!)

  (filterv #(-> % :private not) (:vars (__r/outline 'co.multiply.quiescent)))
  (co.multiply.remontoire.api/vars 'capacity!)
  (co.multiply.remontoire.api/file 'co.multiply.remontoire.api)

  :-)
