(ns creatr.pipelines.generate
  (:require
   [creatr.classification.scoring :as scoring]
   [creatr.services.llm :as llm]
   [creatr.timeline.swizzle :as swizzle]
   [creatr.creation :as creation]
   [creatr.db.timeline :as db-timeline]
   [creatr.db.core :as db-core]))

(defn generate-video!
  "Orchestrates the full CREATR pipeline."
  [user-id match-video-id query target-duration opts & [folder-name]]
  (let [openai-key (System/getProperty "OPENAI_KEY")
        z-key (System/getProperty "ANTHROPIC_KEY")
        svc (llm/llm-service z-key)
        folder-id (if (nil? folder-name)
                    nil
                    (db-core/get-folder-id user-id folder-name))

        style-weight (get opts :style-weight 0.4)
        query-weight (get opts :query-weight 0.8)
        threshold (get opts :threshold 0.6)

        existing-timeline (db-timeline/get-timeline match-video-id)

        timeline (if (seq existing-timeline)
                   (do
                     (println "Using cached timeline for video" match-video-id)
                     existing-timeline)
                   (do
                     (println "Generating new timeline for video" match-video-id)
                     (let [new-t (scoring/classify-video-beats svc match-video-id)]
                       (db-timeline/insert-timeline! match-video-id new-t)
                       new-t)))

        _ (println (scoring/get-video-timeline timeline))

        results (scoring/find-candidates-for-timeline svc openai-key timeline query threshold query-weight style-weight folder-id)

        hard-count (min (* 2 (count timeline)) (count results))

        swizzled (swizzle/swizzle-timeline timeline hard-count)
        _ (println "Swizzled timeline size:" (count swizzled))

        final-sequence (scoring/match-segments swizzled results)

        prepared-clips (creation/prepare-sequence final-sequence target-duration)

        filename (str "gen_" match-video-id "_" (System/currentTimeMillis) ".mp4")]

    ;; 7. Create (Render & Upload)
    (creation/create-video user-id prepared-clips filename)))

(comment
  (def query "Give me a video showcasing our fun weekend in miami")
  (def opts {:style-weight 0.7 :query-weight 0.8 :threshold 0.5})
  (generate-video! "user-123" 3 query 12 opts "miami"))
