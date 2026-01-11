(ns creatr.db.media
  (:require [creatr.db.core :as db]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [clojure.string :as st]
            [cheshire.core :as json]))

(defn insert-match-video! [user-id video-data]
  (let [record {:file_path (:file-path video-data)
                :factual_summary (get-in video-data [:summary :factual_summary])
                :creative_summary (get-in video-data [:summary :creative_summary])
                :embedding (str "[" (st/join "," (:embedding video-data)) "]")}]
    (jdbc/execute-one! (db/get-db-spec)
                       ["INSERT INTO match_video (user_id, file_path, factual_summary, creative_summary, embedding)
                         VALUES (?, ?, ?, ?, ?::vector) RETURNING id"
                        user-id
                        (:file_path record)
                        (:factual_summary record)
                        (:creative_summary record)
                        (:embedding record)]
                       {:return-keys true})))

(defn insert-match-segment! [user-id video-id seg]
  (let [record (merge seg {:match_video_id video-id
                           :start_time (:start seg)
                           :end_time (:end seg)
                           :motion (json/generate-string (:motion seg))})]
    (jdbc/execute-one! (db/get-db-spec)
                       ["INSERT INTO match_segment 
                         (match_video_id, user_id, start_time, end_time, salience, motion,
                          factual_content, activity_state, setting_context, aesthetic, coloring, cinematography, intended_showcase,
                          content_embedding, style_embedding)
                         VALUES (?, ?, ?, ?, ?, ?::jsonb, 
                                 ?, ?, ?, ?, ?, ?, ?,
                                 ?::vector, ?::vector)"
                        (:match_video_id record)
                        user-id
                        (:start_time record)
                        (:end_time record)
                        (:salience record)
                        (:motion record)
                        (:factual_content record)
                        (:activity_state record)
                        (:setting_context record)
                        (:aesthetic record)
                        (:coloring record)
                        (:cinematography record)
                        (:intended_showcase record)
                        (db/vec->str (:content_embedding record))
                        (db/vec->str (:style_embedding record))])))

(defn delete-video-record [id]
  (jdbc/execute! (db/get-db-spec) ["DELETE FROM match_video WHERE id = ?" id]))

(defn reset-matches! []
  (jdbc/execute! (db/get-db-spec) ["TRUNCATE match_segment, match_video RESTART IDENTITY"]))

(defn get-match-video
  "Gets all information for a match video, excluding embeddings"
  [video-id]
  (->> (jdbc/execute! (db/get-db-spec)
                      ["SELECT id, match_video_id, start_time, end_time, salience, motion,
                               factual_content, activity_state, setting_context, aesthetic, coloring, cinematography, intended_showcase
                        FROM match_segment
                        WHERE match_video_id = ?
                        ORDER BY start_time ASC" video-id]
                      {:builder-fn rs/as-unqualified-lower-maps})
       (mapv #(update % :motion db/parse-db-json))))

(defn get-match-video-with-embeddings
  "Gets all information for a match video, INCLUDING combined content/style embeddings."
  [video-id]
  (->> (jdbc/execute! (db/get-db-spec)
                      ["SELECT *
                        FROM match_segment
                        WHERE match_video_id = ?
                        ORDER BY start_time ASC" video-id]
                      {:builder-fn rs/as-unqualified-lower-maps})
       (mapv (fn [row]
               (-> row
                   (update :motion db/parse-db-json)
                   (update :content_embedding db/parse-db-json)
                   (update :style_embedding db/parse-db-json))))))

(defn insert-source-media!
  "Inserts a record into the source_media table with combined embeddings."
  [user-id media-data]
  (let [record (merge media-data {:motion (json/generate-string (:motion media-data))})]
    (jdbc/execute-one! (db/get-db-spec)
                       ["INSERT INTO source_media 
                         (user_id, folder_id, type, file_path, salience, motion,
                          factual_content, activity_state, setting_context, aesthetic, coloring, cinematography, intended_showcase,
                          content_embedding, style_embedding)
                         VALUES (?, ?, ?, ?, ?, ?::jsonb, 
                                 ?, ?, ?, ?, ?, ?, ?,
                                 ?::vector, ?::vector) RETURNING id"
                        user-id
                        (:folder_id record)
                        (:type record)
                        (:file_path record)
                        (:salience record)
                        (:motion record)
                        (:factual_content record)
                        (:activity_state record)
                        (:setting_context record)
                        (:aesthetic record)
                        (:coloring record)
                        (:cinematography record)
                        (:intended_showcase record)
                        (db/vec->str (:content_embedding record))
                        (db/vec->str (:style_embedding record))]
                       {:return-keys true})))

(comment (jdbc/execute! (db/get-db-spec)
                        ["SELECT * FROM source_media"]))
