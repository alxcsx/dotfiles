{:depends [{:to "base" :kind :hard :os "arch"}]
 :os ["linux" "macos"]
 :requires (fn [_] [])
 :install (fn [{:keys [module-dir]}]
            [{:desc "Write a fixture marker"
              :fn (fn [_] (spit (str module-dir "/marker") "ran\n"))}])}
