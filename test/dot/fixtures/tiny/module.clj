(dot.module/defmodule tiny {})

(dot.module/declare-header! {:depends [{:to "base" :kind :hard :os "arch"}]
                             :os ["linux" "macos"]
                             :packages []})

(install
 (step "Write a fixture marker"
       (spit (str (here "marker")) "ran\n")))
