(ns creatr.db.timeline
  (:require [creatr.db.core :as db]
            [next.jdbc :as jdbc]
            [creatr.db.media :as media]
            [next.jdbc.result-set :as rs]))

(defn insert-timeline!
  "Inserts a generated timeline into the cache table."
  [video-id segments]
  (let [rows (map-indexed (fn [i seg]
                            [video-id
                             i
                             (:beat seg)
                             (:secondary_beat seg)
                             (:salience seg)
                             (:energy seg)
                             (:rel-duration seg)])
                          segments)]
    (jdbc/execute-batch! (db/get-db-spec)
                         "INSERT INTO timeline (match_video_id, idx, beat, secondary_beat, salience, energy, rel_duration)
                          VALUES (?, ?, ?, ?, ?, ?, ?)"
                         rows
                         {})))

(defn get-timeline
  "Retrieves the cached timeline beat data and merges it with the heavy 
   match_segment data (embeddings, etc) to reconstruct the full timeline.
   Returns nil if cache is empty or if segment count mismatches."
  [video-id]
  (let [beats (jdbc/execute! (db/get-db-spec)
                             ["SELECT idx, beat, secondary_beat, salience, energy, rel_duration
                               FROM timeline
                               WHERE match_video_id = ?
                               ORDER BY idx ASC" video-id]
                             {:builder-fn rs/as-unqualified-lower-maps})]
    (when (seq beats)
      (let [segments (media/get-match-video-with-embeddings video-id)]
        (if (= (count beats) (count segments))
          (mapv (fn [seg beat-row]
                  (merge seg
                         beat-row
                         ;; Explicitly map snake_case DB column to kebab-case keyword
                         {:rel-duration (:rel_duration beat-row)}))
                segments
                beats)
          (do
            (println "Warning: Timeline cache count mismatch for video" video-id ". Ignoring cache.")
            nil))))))
