(defproject creatr "0.1.0-SNAPSHOT"
  :description "FIXME: write description"
  :url "http://example.com/FIXME"
  :license {:name "EPL-2.0 OR GPL-2.0-or-later WITH Classpath-exception-2.0"
            :url "https://www.eclipse.org/legal/epl-2.0/"}
  :repositories [["vendredi" "https://repository.hellonico.info/repository/hellonico/"]]
  :dependencies [[org.clojure/clojure "1.11.1"]
                 [cheshire "6.1.0"]
                 [clj-http "3.13.1"]
                 [com.github.seancorfield/next.jdbc "1.3.1086"]
                 [org.postgresql/postgresql "42.7.2"]
                 [org.bytedeco/javacv-platform "1.5.10"]]
  :repl-options {:init-ns creatr.core})
