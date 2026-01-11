(ns creatr.db.core
  (:require [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [clojure.string :as st]
            [cheshire.core :as json])
  (:import [org.postgresql.util PGobject]))

(defn get-db-spec []
  (let [use-local? (Boolean/parseBoolean (System/getProperty "USE_LOCAL"))
        use-gcp? (Boolean/parseBoolean (System/getProperty "USE_GCP"))
        instance (System/getProperty "CLOUD_SQL_INSTANCE")]
    (cond
      ;; Supabase / Remote Postgres
      (and (not use-local?) (System/getProperty "SUPABASE_HOST"))
      {:dbtype "postgresql"
       :dbname "postgres"
       :host (System/getProperty "SUPABASE_HOST")
       :port 6543
       :user (or (System/getProperty "SUPABASE_USER") "postgres")
       :password (System/getProperty "SUPABASE_PW")
       :ssl true
       :sslmode "require"}

      ;; GCP Cloud SQL
      (and (not use-local?) use-gcp? instance)
      {:dbtype "postgresql"
       :dbname (or (System/getProperty "GCP_DB_NAME") "creatr")
       :user (or (System/getProperty "GCP_DB_USER") "postgres")
       :password (System/getProperty "GCP_DB_PW")
       :cloudSqlInstance instance
       :socketFactory "com.google.cloud.sql.postgres.SocketFactory"}

      :else
      ;; Local Connection
      {:dbtype "postgresql"
       :dbname "creatr"
       :host "localhost"
       :port 5432
       :user "postgres"
       :password "postgres"})))

(defn- load-query []
  (try (slurp "src/creatr/queries/startup.sql")
       (catch Exception _ nil)))

(def q-startup (load-query))

(defn startup! []
  (when q-startup
    (jdbc/execute! (get-db-spec) [q-startup])))

(defn ensure-user! [user-id]
  (jdbc/execute! (get-db-spec) ["INSERT INTO users (id) VALUES (?) ON CONFLICT (id) DO NOTHING" user-id]))

(defn ensure-folder! [user-id folder-name]
  (when folder-name
    (jdbc/execute-one! (get-db-spec)
                       ["INSERT INTO folders (user_id, name) VALUES (?, ?) 
                         ON CONFLICT (user_id, name) DO UPDATE SET name = EXCLUDED.name 
                         RETURNING id"
                        user-id folder-name]
                       {:return-keys true})))
(defn get-folder-id [user-id name]
  (let [res (jdbc/execute-one! (get-db-spec)
                               ["SELECT id FROM folders WHERE user_id = ? AND name = ?" user-id name])]
    (:folders/id res)))

(defn vec->str [v]
  (if v (str "[" (st/join "," v) "]") nil))

(defn parse-db-json [v]
  (cond
    (instance? PGobject v) (json/parse-string (.getValue v) true)
    (string? v) (json/parse-string v true)
    :else v))

(comment (startup!)
         (println (get-db-spec)))
