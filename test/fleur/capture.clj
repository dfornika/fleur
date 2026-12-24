(ns fleur.capture
  "Test helper: capture Telemere signals emitted from several threads."
  (:require [taoensso.telemere :as t]))

(defmacro with-signals
  "Like `taoensso.telemere/with-signals`, returning `{:keys [value signals]}`,
   but safe when `form` logs from several threads at once, as a workflow run
   does. Telemere's own version collects into a volatile with a non-atomic
   `vswap!`, so signals logged at the same moment can be lost. Exceptions are
   not trapped."
  [form]
  `(let [signals# (atom [])
         value# (t/with-handler+ ::capture
                  (fn ([sig#] (swap! signals# conj sig#)) ([]))
                  {:async nil}
                  ~form)]
     {:value value# :signals @signals#}))
