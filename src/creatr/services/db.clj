
(ns creatr.services.db
  (:require [next.jdbc :as jdbc]
            [next.jdbc.sql :as sql]
            [clojure.string :as st]
            [cheshire.core :as json]))

(def db-spec
  {:dbtype "postgresql"
   :dbname "creatr"
   :host "localhost"
   :port 5432
   :user "postgres"
   :password "postgres"})

(def q-startup (slurp "src/creatr/queries/startup.sql"))

(defn startup! []
  (jdbc/execute! db-spec [q-startup]))

(defn insert-match-video! [video-data]
  (let [record {:file_path (:file-path video-data)
                :factual_summary (get-in video-data [:summary :factual_summary])
                :creative_summary (get-in video-data [:summary :creative_summary])
                :embedding (str "[" (st/join "," (:embedding video-data)) "]")}]
    (jdbc/execute-one! db-spec
                       ["INSERT INTO match_video (file_path, factual_summary, creative_summary, embedding)
                         VALUES (?, ?, ?, ?::vector) RETURNING id"
                        (:file_path record)
                        (:factual_summary record)
                        (:creative_summary record)
                        (:embedding record)]
                       {:return-keys true})))

(defn insert-match-segment! [video-id seg]
  (let [record {:match_video_id video-id
                :start_time (:start seg)
                :end_time (:end seg)
                :salience (:salience seg)
                :motion (json/generate-string (:motion seg))
                :description (:description seg)
                :embedding (str "[" (clojure.string/join "," (:embedding seg)) "]")}]
    (jdbc/execute-one! db-spec
                       ["INSERT INTO match_segment (match_video_id, start_time, end_time, salience, motion, description, embedding)
                         VALUES (?, ?, ?, ?, ?::jsonb, ?, ?::vector)"
                        (:match_video_id record)
                        (:start_time record)
                        (:end_time record)
                        (:salience record)
                        (:motion record)
                        (:description record)
                        (:embedding record)])))

(defn insert-source-media!
  "Inserts a record into the source_media table."
  [media-data]
  (let [record {:type (:type media-data)
                :file_path (:file_path media-data)
                :factual_summary (:factual_summary media-data)
                :creative_summary (:creative_summary media-data)
                :salience (:salience media-data)
                :motion (json/generate-string (:motion media-data))
                :embedding (str "[" (st/join "," (:embedding media-data)) "]")}]
    (jdbc/execute-one! db-spec
                       ["INSERT INTO source_media (type, file_path, factual_summary, creative_summary, salience, motion, embedding)
                         VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::vector) RETURNING id"
                        (:type record)
                        (:file_path record)
                        (:factual_summary record)
                        (:creative_summary record)
                        (:salience record)
                        (:motion record)
                        (:embedding record)]
                       {:return-keys true})))

(defn delete-video-record [id]
  (jdbc/execute! db-spec ["DELETE FROM match_video WHERE id = ?" id]))

(comment
  (startup!)

  (jdbc/execute! db-spec
                 ["SELECT * 
                   FROM match_video
                   LIMIT 2"]))

(comment (delete-video-record 1))
