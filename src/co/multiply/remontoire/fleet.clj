(ns co.multiply.remontoire.fleet
  "What this instance is among others (§15): nothing, by default — an
   instance alone, reached directly. A gateway is the one address a fleet
   is reached through, routing each session to the instance it lives on; a
   node is an instance that also attaches to a gateway, under a name.

   Only the facts live here, in a namespace that requires nothing, so that
   the teaching surface — tool list, instructions, manual, scratch wiring —
   can vary by role without knowing how either role works. The roles
   themselves are `gateway` and `node`."
  (:import
    [java.net InetAddress]))


(def wire
  "The revision of what nodes and a gateway say to each other (§15).
   An attach carries the node's, and a gateway refuses one that is not
   its own: the two agree on every message or on none, and a difference
   found later is found as a file stored wrong."
  1)


(def frame-bytes
  "The most one frame of a fetched request body holds: what a gateway
   writes at a time, and the longest a node will take."
  65536)


;; {:role :gateway | :node, :name str}; empty for an instance alone.
(defonce ^:private state (atom {}))


(defn- made-up-name
  "A name for an instance whose machine gives none: one no other instance
   draws, so two of them do not contend for a name neither chose. It says
   that it was not given, and lasts for the run."
  []
  (apply str "unnamed-" (repeatedly 5 #(rand-nth "bcdfghjkmnpqrstvwxz"))))


(defn default-name
  "The machine's hostname, which is what tells one development machine
   from another; a name made up for the run when the machine will not
   say. A default for want of a better one: the name is the instance's
   whole identity among the fleet, and a host that has a better one gives
   it."
  []
  (or (not-empty (System/getenv "HOSTNAME"))
    (try (not-empty (InetAddress/.getHostName (InetAddress/getLocalHost)))
      (catch Exception _ nil))
    (made-up-name)))


(defn configure!
  "Take a role — `:gateway`, `:node` or nil — and the name this
   instance goes by among the fleet. Set at `init!`, before the port opens."
  [role name]
  (reset! state (if role {:role role :name name} {}))
  nil)


(defn role
  []
  (:role @state))


(defn node-name
  "This instance's name among the fleet, nil for an instance alone."
  []
  (:name @state))


(defn gateway?
  []
  (= :gateway (role)))
