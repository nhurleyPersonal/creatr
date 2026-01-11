(ns creatr.classification.scoring
  (:require [creatr.db.core :as db-core]
            [creatr.db.media :as db-media]
            [creatr.db.scoring :as db-scoring]
            [creatr.services.embeddings :as emb]
            [next.jdbc :as jdbc]
            [clojure.pprint :as pp]
            [cheshire.core :as json]
            [creatr.services.llm :as llm]
            [creatr.creation :as c]
            [creatr.timeline.swizzle :as swizz]
            [creatr.log.observability :as obs]
            [clojure.string :as st]
            [creatr.db.core :as db])
  (:import [org.postgresql.util PGobject]))

(def default-weights
  {:content_embedding 0.45
   :style_embedding   0.25
   :motion            0.10
   :salience          0.05
   :beat              0.10
   :energy            0.05
   :diversity         0.2})

(def embedding-keys
  [:content_embedding
   :style_embedding])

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
  (if (and v1 v2)
    (let [dot (reduce + (map * v1 v2))
          mag1 (Math/sqrt (reduce + (map * v1 v1)))
          mag2 (Math/sqrt (reduce + (map * v2 v2)))]
      (if (or (zero? mag1) (zero? mag2)) 0.0 (/ dot (* mag1 mag2))))
    0.0))

(defn- score-motion [t-motion s-motion]
  (let [tm (:mean-mag t-motion 0.0)
        sm (:mean-mag s-motion 0.0)
        diff (Math/abs (- tm sm))]
    (max 0.0 (- 1.0 (/ diff 10.0)))))

(defn- score-beats [t-beat t-sec c-beat c-sec]
  (let [p-match (if (and t-beat c-beat (= t-beat c-beat)) 1.0 0.0)
        s-match (if (and t-sec c-sec (= t-sec c-sec)) 0.5 0.0)
        cross-match (if (or (and t-beat c-sec (= t-beat c-sec))
                            (and t-sec c-beat (= t-sec c-beat)))
                      0.25 0.0)]
    (+ p-match s-match cross-match)))

(defn- score-energy [t-energy c-energy]
  (let [diff (Math/abs (- (double (or t-energy 0.5))
                          (double (or c-energy 0.5))))]
    (max 0.0 (- 1.0 diff))))

(defn classify-video-beats
  "Fetches segments for a video (excluding embeddings), classifies them,
   and returns the segments enriched with beat data and relative duration."
  [svc video-id]
  (let [segments-light (db-media/get-match-video video-id)
        _ (println)
        _ (println "Classifying beats for" (count segments-light) "segments...")

        classifications ((:classify-beats svc) segments-light)
        class-map (reduce (fn [acc c] (assoc acc (:id c) c)) {} classifications)

        segments-heavy (db-media/get-match-video-with-embeddings video-id)

        total-duration (reduce (fn [acc seg]
                                 (+ acc (- (:end_time seg) (:start_time seg))))
                               0.0
                               segments-heavy)]

    (mapv (fn [seg]
            (let [dur (- (:end_time seg) (:start_time seg))
                  rel-dur (if (pos? total-duration) (/ dur total-duration) 0.0)
                  base (if-let [cls (get class-map (:id seg))]
                         (merge seg (select-keys cls [:beat :secondary_beat :energy]))
                         seg)]
              (assoc base :rel-duration rel-dur)))
          segments-heavy)))

(defn get-video-timeline [segments]
  (mapv #(select-keys % [:beat :secondary_beat :salience :energy :rel-duration]) segments))

(defn find-candidates-for-timeline
  "Iterates over the target timeline. For each segment, blends the User Query embedding
   with the Segment's content embedding to find specific candidates for that moment.
   Returns a distinct pool of all candidates found."
  [svc openai-key timeline user-query threshold query-weight style-weight folder-id]
  (println "Generating global embedding for User Query...")
  (let [v-query (emb/get-embedding openai-key user-query)
        context-weight (- 1.0 query-weight)]

    (let [all-candidates
          (mapcat (fn [seg]
                    (if-let [v-seg-content (:content_embedding seg)]
                      (let [search-content (weighted-vector-sum v-query query-weight v-seg-content context-weight)
                            str-content    (str "[" (st/join "," search-content) "]")

                            v-seg-style    (:style_embedding seg)
                            str-style      (when v-seg-style (str "[" (st/join "," v-seg-style) "]"))]

                        (db-scoring/find-candidates str-content str-style style-weight threshold folder-id))

                      []))
                  timeline)]

      (if (empty? all-candidates)
        []
        (let [unique-candidates (vals (reduce (fn [acc c]
                                                (assoc acc (:source_media/id c) c))
                                              {}
                                              all-candidates))

              _ (println "Found" (count unique-candidates) "unique candidates across" (count timeline) "timeline segments.")

              candidates-light (mapv (fn [c]
                                       {:id (:source_media/id c)
                                        :factual_content (:source_media/factual_content c)
                                        :intended_showcase (:source_media/intended_showcase c)
                                        :aesthetic (:source_media/aesthetic c)
                                        :setting_context (:source_media/setting_context c)
                                        :cinematography (:source_media/cinematography c)
                                        :activity_state (:source_media/activity_state c)
                                        :start_time (:start_time c)
                                        :end_time (:end_time c)
                                        :salience (:source_media/salience c)
                                        :motion (parse-db-json (:source_media/motion c))})
                                     unique-candidates)

              _ (println "Classifying beats for" (count candidates-light) "candidates...")
              classifications ((:classify-candidate-beats svc) candidates-light)
              class-map (reduce (fn [acc c] (assoc acc (:id c) c)) {} classifications)]

          (mapv (fn [cand]
                  (if-let [cls (get class-map (:source_media/id cand))]
                    (merge cand (select-keys cls [:beat :secondary_beat :energy]))
                    cand))
                unique-candidates))))))

(defn- parse-candidate-embeddings [cand]
  (reduce (fn [acc k]
            (let [emb-k (keyword (str (name k))) ;; removed _embedding specific suffix logic as keys match
                  db-key (keyword "source_media" (name k))]
              (assoc acc emb-k (parse-db-json (get cand db-key)))))
          cand
          embedding-keys))

(defn match-segments
  "Scores and matches source candidates to target segments using multi-dimensional semantic scoring.
   Input: swizzled-timeline (vector of segments), candidates (vector of source clips)."
  [swizzled-timeline candidates & [weights]]
  (let [w (merge default-weights weights)

        candidates (mapv (fn [c]
                           (-> c
                               (parse-candidate-embeddings)
                               (assoc :parsed-motion (parse-db-json (:source_media/motion c))
                                      :duration (- (:end_time c) (:start_time c)))))
                         candidates)]

    (println "Matching" (count swizzled-timeline) "timeline segments against" (count candidates) "candidates...")

    (loop [segments swizzled-timeline
           used-ids #{}
           used-embs []
           results []]
      (if (empty? segments)
        results
        (let [seg (first segments)
              seg-motion (if (string? (:motion seg)) (json/parse-string (:motion seg) true) (:motion seg))

              scored (map (fn [cand]
                            (let [semantic-score (reduce (fn [sum k]
                                                           (let [emb-k k
                                                                 v1 (get seg emb-k)
                                                                 v2 (get cand emb-k)]
                                                             (if (and v1 v2)
                                                               (let [sim (cosine-similarity v1 v2)
                                                                     weight (get w k 0.0)]
                                                                 (+ sum (* sim weight)))
                                                               sum)))
                                                         0.0
                                                         embedding-keys)

                                  mot (score-motion seg-motion (:parsed-motion cand))
                                  sal (/ (or (:source_media/salience cand) 0) 100.0)
                                  beat (score-beats (:beat seg) (:secondary_beat seg)
                                                    (:beat cand) (:secondary_beat cand))

                                  eng (score-energy (:energy seg) (:energy cand))

                                  id-penalty (if (contains? used-ids (:source_media/id cand)) 1.0 0.0)

                                  ;; Use content_embedding for diversity check instead of intended_showcase
                                  src-content (:content_embedding cand)
                                  sem-penalty (if (and src-content (seq used-embs))
                                                (apply max (map #(cosine-similarity src-content %) used-embs))
                                                0.0)

                                  novelty (+ (* id-penalty 5.0) sem-penalty)

                                  final-score (+ semantic-score
                                                 (* (:motion w) mot)
                                                 (* (:salience w) sal)
                                                 (* (:beat w) beat)
                                                 (* (:energy w) eng)
                                                 (* -1 (:diversity w) novelty))]

                              (assoc cand :match-score final-score)))
                          candidates)

              sorted (sort-by :match-score > scored)
              best (first sorted)]

          (recur (rest segments)
                 (if best (conj used-ids (:source_media/id best)) used-ids)
                 (if best (conj used-embs (:content_embedding best)) used-embs)
                 (conj results {:segment seg :candidate best})))))))

(comment
  (def openai-key (System/getProperty "OPENAI_KEY"))
  (def anthropic-key (System/getProperty "ANTHROPIC_KEY"))
  (def z-key (System/getProperty "Z_API"))
  (def svc (llm/z-service z-key))
  (def video-id 1)
  (def query "Give me a video showcasing the bar and drinks at the restaurant, specifically, show the bartender")

  (def timeline (classify-video-beats svc video-id))

  (def results (find-candidates-for-timeline svc openai-key  timeline query  0.3 0.6 0.2))

  (obs/print-candidate-analysis query results)

  (def hard-count (min (* 2 (count timeline)) (count results)))

  (def swizzled (swizz/swizzle-timeline timeline hard-count))

  (reduce + (map #(:rel-duration %) swizzled))

  (def fin (match-segments swizzled results))

  (pp/pprint (first (db-media/get-match-video 1)))

  (pp/pprint fin)
  (def prepared (c/prepare-sequence fin 14))
  (pp/pprint prepared)
  (c/create-video prepared "test.mp4"))
