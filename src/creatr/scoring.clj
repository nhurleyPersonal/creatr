(ns creatr.scoring
  (:require [creatr.services.db :as db]
            [creatr.services.embeddings :as emb]
            [next.jdbc :as jdbc]
            [clojure.pprint :as pp]
            [cheshire.core :as json]
            [clojure.string :as st])
  (:import [org.postgresql.util PGobject]))

(defn- weighted-vector-sum
  "Blends two vectors: (v1 * w1) + (v2 * w2)"
  [v1 w1 v2 w2]
  (mapv (fn [x y] (+ (* x w1) (* y w2))) v1 v2))

(defn- parse-db-json [v]
  (cond
    (vector? v) v
    (map? v) v
    (string? v) (json/parse-string v true)
    (instance? PGobject v) (json/parse-string (.getValue v) true)
    :else v))

(defn- cosine-similarity [v1 v2]
  (let [dot (reduce + (map * v1 v2))
        mag1 (Math/sqrt (reduce + (map * v1 v1)))
        mag2 (Math/sqrt (reduce + (map * v2 v2)))]
    (if (or (zero? mag1) (zero? mag2)) 0.0 (/ dot (* mag1 mag2)))))

(defn- score-motion [t-motion s-motion]
  (let [tm (:mean-mag t-motion 0.0)
        sm (:mean-mag s-motion 0.0)
        diff (Math/abs (- tm sm))]
    (max 0.0 (- 1.0 (/ diff 10.0)))))

(defn- score-duration [t-dur s-dur]
  (if (>= s-dur t-dur)
    1.0
    (/ s-dur t-dur)))

(defn find-similar-segments
  "Finds segments in source_media similar to the target video context + user query.
   query-weight: 0.0 to 1.0 (e.g., 0.8 means 80% user query, 20% video context)."
  [openai-key target-video-id user-query threshold query-weight]
  (let [;; 1. Fetch Target Context
        target (jdbc/execute-one! db/db-spec
                                  ["SELECT factual_summary FROM match_video WHERE id = ?" target-video-id])

        _ (when-not target
            (throw (ex-info "Target video not found" {:id target-video-id})))

        _ (println "Generating embeddings for query and context...")
        v-query   (emb/get-embedding openai-key user-query)
        v-context (emb/get-embedding openai-key (:match_video/factual_summary target))

        context-weight (- 1.0 query-weight)
        final-vector (weighted-vector-sum v-query query-weight v-context context-weight)

        emb-vector-str (str "[" (st/join "," final-vector) "]")]

    (jdbc/execute! db/db-spec
                   ["SELECT id, file_path,
                            (motion->>'start')::float as start_time,
                            (motion->>'end')::float as end_time,
                            salience,
                            factual_summary as description,
                            1 - (embedding <=> ?::vector) as similarity
                     FROM source_media
                     WHERE 1 - (embedding <=> ?::vector) > ?
                     ORDER BY similarity DESC"
                    emb-vector-str emb-vector-str threshold])))

(defn match-segments
  "Scores and matches source candidates to target segments.
   Returns {match_segment_id [source_media_id ...]} sorted by score."
  [target-video-id candidates & [weights]]
  (let [w (merge {:semantic 2.0
                  :motion 1.0
                  :duration 1.0
                  :salience 0.5
                  :diversity 2.0} weights)

        target-segments (jdbc/execute! db/db-spec
                                       ["SELECT * FROM match_segment WHERE match_video_id = ? ORDER BY start_time ASC"
                                        target-video-id])

        ;; Pre-process candidates for faster scoring
        candidates (mapv (fn [c]
                           (assoc c
                                  :parsed-emb (parse-db-json (:source_media/embedding c))
                                  :parsed-motion (parse-db-json (:source_media/motion c))
                                  :duration (- (:end_time c) (:start_time c))))
                         candidates)]

    (println "Matching" (count target-segments) "segments against" (count candidates) "candidates...")

    (loop [segments target-segments
           used-ids #{}
           used-embs []
           results {}]
      (if (empty? segments)
        results
        (let [seg (first segments)
              seg-emb (parse-db-json (:match_segment/embedding seg))
              seg-motion (parse-db-json (:match_segment/motion seg))
              seg-dur (- (:match_segment/end_time seg) (:match_segment/start_time seg))

              scored (map (fn [cand]
                            (let [src-emb (:parsed-emb cand)

                                  ;; 1. Semantic Score
                                  sim (cosine-similarity seg-emb src-emb)

                                  ;; 2. Motion Score
                                  mot (score-motion seg-motion (:parsed-motion cand))

                                  ;; 3. Duration Score
                                  dur (score-duration seg-dur (:duration cand))

                                  ;; 4. Salience Score
                                  sal (/ (or (:source_media/salience cand) 0) 100.0)

                                  ;; 5. Novelty Penalty
                                  id-penalty (if (contains? used-ids (:source_media/id cand)) 1.0 0.0)
                                  sem-penalty (if (seq used-embs)
                                                (apply max (map #(cosine-similarity src-emb %) used-embs))
                                                0.0)
                                  novelty (+ (* id-penalty 5.0) sem-penalty)

                                  final-score (+ (* (:semantic w) sim)
                                                 (* (:motion w) mot)
                                                 (* (:duration w) dur)
                                                 (* (:salience w) sal)
                                                 (* -1 (:diversity w) novelty))]

                              (assoc cand :match-score final-score)))
                          candidates)

              sorted (sort-by :match-score > scored)
              top-matches (take 5 sorted)
              best (first top-matches)]

          (recur (rest segments)
                 (if best (conj used-ids (:source_media/id best)) used-ids)
                 (if best (conj used-embs (:parsed-emb best)) used-embs)
                 (assoc results (:match_segment/id seg) (mapv :source_media/id top-matches))))))))

(comment
  (def openai-key (System/getProperty "OPENAI_KEY"))

  ;; Example: Find clips similar to video ID 1, adding "upbeat cooking" context, threshold 0.4
  (def results (find-similar-segments openai-key 3 "want clips of food, beverages, service, and atmosphere/vibe" 0.4 0.5))

  (def fin (match-segments 3 results))

  (clojure.pprint/pprint fin)

  (let [top-ids (->> (vals fin)
                     (map #(take 2 %))
                     flatten
                     distinct
                     (map int)
                     int-array)

        sources (jdbc/execute! db/db-spec
                               ["SELECT id, file_path FROM source_media WHERE id = ANY(?)" top-ids])

        id->path (zipmap (map :source_media/id sources)
                         (map :source_media/file_path sources))]

    (clojure.pprint/pprint
     (reduce-kv (fn [acc seg-id src-ids]
                  (assoc acc seg-id (mapv id->path (take 2 src-ids))))
                {}
                fin))))
