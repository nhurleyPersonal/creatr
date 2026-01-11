(ns creatr.classification.pipeline
  (:require [creatr.classification.frames :as f]
            [clojure.stacktrace :as stack]
            [creatr.services.embeddings :as emb]
            [creatr.db.core :as db-core]
            [creatr.db.media :as db]
            [creatr.services.storage :as storage]
            [clojure.edn :as edn]
            [clojure.string :as st]
            [clojure.java.io :as io]
            [creatr.services.llm :as llm]))

(defn generate-perceptions [svc segments]
  (mapv (fn [seg]
          (let [images (:outputs seg)]
            (if (empty? images)
              (assoc seg :perceptions [])
              (let [perceptions ((:describe-images svc) images)]
                (println "Perceiving segment" (:start seg) "-" (:end seg))
                (assoc seg :perceptions perceptions)))))
        segments))

(defn generate-descriptions [svc segments]
  (mapv (fn [seg]
          (let [context (select-keys seg [:type :start :end :duration :motion :perceptions])
                desc-map ((:describe-segment-action svc) context)]
            (println "Describing segment" (:start seg) "-" (:end seg))
            (merge seg desc-map)))
        segments))

(defn generate-salience [svc segments]
  (println "Ranking salience for" (count segments) "segments...")
  (let [context (mapv (fn [s]
                        (assoc (select-keys s [:type :duration :motion])
                               :description (str (:factual_content s) " " (:activity_state s))))
                      segments)
        scores ((:rank-salience svc) context)]

    (if (= (count scores) (count segments))
      (mapv (fn [seg score] (assoc seg :salience score)) segments scores)
      (do
        (println "Error: Received" (count scores) "scores for" (count segments) "segments.")
        segments))))

(defn generate-video-summary [svc segments]
  (println "Generating video summaries...")
  (let [context (mapv (fn [s] (select-keys s [:type :start :end :duration :description :salience :perceptions])) segments)
        summarizer (:summarize-video svc)]
    (if summarizer
      (summarizer context)
      (do
        (println "ERROR: :summarize-video function missing in service map.")
        {:factual_summary "Error generating summary" :creative_summary "Error generating summary"}))))

(defn analyze-content
  "Runs the vision and text LLM pipeline. Returns a map of analysis results."
  [api-key input-file]
  (let [svc (llm/z-service api-key)

        segments (f/extract-frames input-file)

        perceptions (generate-perceptions svc segments)

        descriptions (generate-descriptions svc perceptions)

        scored (generate-salience svc descriptions)

        summary (generate-video-summary svc scored)]

    {:file-path input-file
     :summary summary
     :segments scored}))

(defn enrich-analysis
  "Generates embeddings for the summary and all segments.
   Aggregates fields into :content_embedding and :style_embedding.
   Returns a new analysis map with :embedding keys added."
  [openai-key analysis-data]
  (println "Enriching analysis with embeddings...")
  (let [summary (:summary analysis-data)
        segments (:segments analysis-data)

        video-text (str (:factual_summary summary) "\n\n" (:creative_summary summary))
        video-embedding (emb/get-embedding openai-key video-text)

        enriched-segments (mapv (fn [seg]
                                  (let [;; Define text groups
                                        content-text (st/join " " (keep seg [:factual_content :activity_state :setting_context :intended_showcase]))
                                        style-text (st/join " " (keep seg [:aesthetic :coloring :cinematography]))

                                        ;; Generate embeddings
                                        content-emb (when (not (st/blank? content-text))
                                                      (emb/get-embedding openai-key content-text))
                                        style-emb (when (not (st/blank? style-text))
                                                    (emb/get-embedding openai-key style-text))]

                                    (cond-> seg
                                      content-emb (assoc :content_embedding content-emb)
                                      style-emb   (assoc :style_embedding style-emb))))
                                segments)]

    (let [failed-content (count (filter #(nil? (:content_embedding %)) enriched-segments))
          failed-style (count (filter #(nil? (:style_embedding %)) enriched-segments))]

      (when (or (> failed-content 0) (> failed-style 0))
        (println "WARNING: Missing embeddings - Content:" failed-content "Style:" failed-style)))

    (-> analysis-data
        (assoc :embedding video-embedding)
        (assoc :segments enriched-segments))))

(defn store-analysis
  "Takes the ENRICHED analysis result (with embeddings) and saves to Postgres.
   storage-type: :match or :source
   folder-name: Optional name of the folder (only used for :source storage)"
  [user-id enriched-data storage-type folder-name]
  (println "Storing enriched data for" (:file-path enriched-data) "as" storage-type "for user" user-id "Folder:" folder-name "...")

  (db-core/ensure-user! user-id)

  (let [segments (:segments enriched-data)]

    (case storage-type
      :match
      (let [video-record (db/insert-match-video! user-id enriched-data)
            video-id (:match_video/id video-record)]

        (println "Video saved with ID:" video-id)
        (doseq [seg segments]
          (when (:content_embedding  seg)
            (db/insert-match-segment! user-id video-id seg))))

      :source
      (let [folder-rec (when folder-name (db-core/ensure-folder! user-id folder-name))
            folder-id (:folders/id folder-rec)]
        (when folder-id (println "Resolved folder" folder-name "to ID" folder-id))

        (doseq [seg segments]
          (when (:content_embedding seg)
            (let [motion-data (merge (:motion seg)
                                     {:start (:start seg)
                                      :end (:end seg)})
                  media-data (merge seg
                                    {:type "video_segment"
                                     :file_path (:file-path enriched-data)
                                     :folder_id folder-id
                                     :motion motion-data})]
              (db/insert-source-media! user-id media-data)))))

      (println "Unknown storage type:" storage-type))

    (println "Storage complete.")))

(defn- get-state-uri [filename]
  (str "gs://" (storage/get-bucket-name) "/sys/pipeline_state/output/" filename))

(defn save-state [data filename]
  (let [temp-file (io/file "tmp" filename)]
    (spit temp-file (pr-str data))
    (storage/store-file :sys nil "pipeline_state" :output temp-file)
    (io/delete-file temp-file true)
    (println "Saved intermediate state to GCS:" filename)))

(defn load-state [filename]
  (let [uri (get-state-uri filename)
        temp-file (io/file "tmp" filename)]
    (storage/download-file uri (.getPath temp-file))
    (let [data (edn/read-string (slurp temp-file))]
      (io/delete-file temp-file true)
      data)))

(defn process-video
  "Runs the full pipeline: Analyze -> Enrich -> Store.
   Accepts local file path, File object, or gs:// URI.
   Saves intermediate states to GCS and cleans them up upon success."
  [llm-key openai-key user-id folder-name input storage-type]
  (let [tmp-dir (io/file "tmp")
        _ (when-not (.exists tmp-dir) (.mkdirs tmp-dir))

        input-str (if (instance? java.io.File input) (.getAbsolutePath input) input)
        is-gcs? (st/starts-with? input-str "gs://")

        local-video-file (if is-gcs?
                           (let [filename (last (st/split input-str #"/"))
                                 dest (io/file tmp-dir filename)]
                             (println "Downloading video from" input-str "to" (.getPath dest))
                             (storage/download-file input-str (.getPath dest))
                             dest)
                           (io/file input-str))

        input-path (.getAbsolutePath local-video-file)

        base-name (-> local-video-file .getName (st/split #"\.") first)
        analysis-filename (str base-name "_analysis.edn")
        enriched-filename (str base-name "_enriched.edn")

        analysis-uri (get-state-uri analysis-filename)
        enriched-uri (get-state-uri enriched-filename)]

    (try
      (try
        (println "\n--- Phase 1: Analysis ---")
        (let [analysis (if (storage/exists? analysis-uri)
                         (do (println "Found existing analysis state in GCS. Loading...")
                             (load-state analysis-filename))
                         (let [res (analyze-content llm-key input-path)
                               res (assoc res :file-path input-str)]
                           (save-state res analysis-filename)
                           res))]

          ;; Phase 2: Enrich
          (println "\n--- Phase 2: Enrichment ---")
          (let [enriched (if (storage/exists? enriched-uri)
                           (do (println "Found existing enriched state in GCS. Loading...")
                               (load-state enriched-filename))
                           (let [res (enrich-analysis openai-key analysis)]
                             (save-state res enriched-filename)
                             res))]

            ;; Phase 3: Store
            (println "\n--- Phase 3: Storage ---")
            (store-analysis user-id enriched storage-type folder-name)

            ;; Phase 4: Cleanup State
            (println "\n--- Cleanup State ---")
            (try
              (storage/delete-file analysis-uri)
              (storage/delete-file enriched-uri)
              (catch Exception e
                (println "Warning: Failed to cleanup GCS state files:" (.getMessage e))))
            (println "Intermediate state files deleted.")

            {:status :success
             :file input-path
             :storage-type storage-type}))

        (catch Exception e
          (println "\n!!! Pipeline Failed !!!")
          (println "Error Type:" (class e))
          (println "Error Message:" (.getMessage e))
          (println "--- Stack Trace ---")
          (stack/print-stack-trace e)
          (println "-------------------")
          (println "Intermediate files have been preserved in GCS.")
          (throw e)))

      (finally
        (when is-gcs?
          (println "Cleaning up local video file:" input-path)
          (io/delete-file local-video-file true))))))
