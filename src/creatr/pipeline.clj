(ns creatr.pipeline
  (:require [creatr.frames :as f]
            [clojure.pprint :as pp]
            [cheshire.core :as json]
            [creatr.services.embeddings :as emb]
            [creatr.services.db :as db]
            [clojure.edn :as edn]
            [clojure.string :as st]
            [clojure.java.io :as io]
            [creatr.services.llm :as llm]))

(defn generate-perceptions [svc segments]
  (mapv (fn [seg]
          (let [images (:outputs seg)]
            (if (empty? images)
              (assoc seg :perceptions [])
              (let [response ((:describe-images svc) images)
                    perceptions (llm/extract-perceptions response)]
                (println "Perceiving segment" (:start seg) "-" (:end seg))
                (assoc seg :perceptions perceptions)))))
        segments))

(defn generate-descriptions [svc segments]
  (mapv (fn [seg]
          (let [context (select-keys seg [:type :start :end :duration :motion :perceptions])
                response ((:describe-segment-action svc) context)
                text (llm/extract-text response)]
            (println "Describing segment action" (:start seg) "-" (:end seg))
            (assoc seg :description text)))
        segments))

(defn generate-salience [svc segments]
  (println "Ranking salience for" (count segments) "segments...")
  (let [context (mapv (fn [s] (select-keys s [:type :duration :description :motion :perceptions])) segments)
        response ((:rank-salience svc) context)
        scores (llm/extract-perceptions response)]

    (if (= (count scores) (count segments))
      (mapv (fn [seg score] (assoc seg :salience score)) segments scores)
      (do
        (println "Error: Received" (count scores) "scores for" (count segments) "segments.")
        segments))))

(defn generate-video-summary [svc segments]
  (println "Generating video summaries...")
  (let [context (mapv (fn [s] (select-keys s [:type :start :end :duration :description :salience :perceptions])) segments)
        response ((:summarize-video svc) context)
        text (llm/extract-text response)
        json-str (or (re-find #"(?s)\{.*\}" text) text)]
    (try
      (json/parse-string json-str true) ;; true for keyword keys
      (catch Exception e
        (println "Error parsing summary JSON:" (.getMessage e))
        {:raw-text text}))))

(defn analyze-content
  "Runs the vision and text LLM pipeline. Returns a map of analysis results."
  [anthropic-key input-file]
  (let [svc (llm/llm-service anthropic-key)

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
   Returns a new analysis map with :embedding keys added."
  [openai-key analysis-data]
  (println "Enriching analysis with embeddings...")
  (let [summary (:summary analysis-data)
        segments (:segments analysis-data)

        ;; 1. Embed Video Summary
        video-text (str (:factual_summary summary) "\n\n" (:creative_summary summary))
        video-embedding (emb/get-embedding openai-key video-text)

        ;; 2. Embed Segments (using pmap for concurrency if desired, mapv for safety)
        enriched-segments (mapv (fn [seg]
                                  (let [emb (emb/get-embedding openai-key (:description seg))]
                                    (assoc seg :embedding emb)))
                                segments)]

    (-> analysis-data
        (assoc :embedding video-embedding)
        (assoc :segments enriched-segments))))

(defn store-analysis
  "Takes the ENRICHED analysis result (with embeddings) and saves to Postgres.
   storage-type: :match or :source"
  [enriched-data storage-type]
  (println "Storing enriched data for" (:file-path enriched-data) "as" storage-type "...")

  (let [segments (:segments enriched-data)]

    (case storage-type
      :match
      (let [video-record (db/insert-match-video! enriched-data)
            video-id (:match_video/id video-record)]

        (println "Video saved with ID:" video-id)
        (doseq [seg segments]
          (when (:embedding seg)
            (db/insert-match-segment! video-id seg))))

      :source
      (doseq [seg segments]
        (when (:embedding seg)
          (let [motion-data (merge (:motion seg)
                                   {:start (:start seg)
                                    :end (:end seg)})
                media-data {:type "video_segment"
                            :file_path (:file-path enriched-data)
                            :factual_summary (:description seg)
                            :creative_summary nil
                            :salience (:salience seg)
                            :motion motion-data
                            :embedding (:embedding seg)}]
            (db/insert-source-media! media-data))))

      (println "Unknown storage type:" storage-type))

    (println "Storage complete.")))

(defn save-state [data filename]
  (spit filename (pr-str data))
  (println "Saved intermediate state to" filename))

(defn load-state [filename]
  (edn/read-string (slurp filename)))

(defn process-video
  "Runs the full pipeline: Analyze -> Enrich -> Store.
   Saves intermediate states to disk and cleans them up upon success.
   Checks for existing intermediate files to resume progress."
  [anthropic-key openai-key input-file storage-type]
  (let [tmp-dir (io/file "tmp")
        base-name (-> input-file
                      (st/replace "/" "_")
                      (st/replace "\\" "_")
                      (st/split #"\.")
                      first)
        analysis-file (str "tmp/" base-name "_analysis.edn")
        enriched-file (str "tmp/" base-name "_enriched.edn")]

    (when-not (.exists tmp-dir)
      (.mkdirs tmp-dir))

    (try
      ;; 1. Analyze
      (println "\n--- Phase 1: Analysis ---")
      (let [analysis (if (.exists (io/file analysis-file))
                       (do (println "Found existing analysis state. Loading...")
                           (load-state analysis-file))
                       (let [res (analyze-content anthropic-key input-file)]
                         (save-state res analysis-file)
                         res))]

        ;; 2. Enrich
        (println "\n--- Phase 2: Enrichment ---")
        (let [enriched (if (.exists (io/file enriched-file))
                         (do (println "Found existing enriched state. Loading...")
                             (load-state enriched-file))
                         (let [res (enrich-analysis openai-key analysis)]
                           (save-state res enriched-file)
                           res))]

          ;; 3. Store
          (println "\n--- Phase 3: Storage ---")
          (store-analysis enriched storage-type)

          ;; 4. Cleanup
          (println "\n--- Cleanup ---")
          (io/delete-file analysis-file true)
          (io/delete-file enriched-file true)
          (println "Intermediate files deleted.")

          {:status :success
           :file input-file
           :storage-type storage-type}))
      (catch Exception e
        (println "\n!!! Pipeline Failed !!!")
        (println "Error:" (.getMessage e))
        (println "Intermediate files have been preserved at:" analysis-file "and" enriched-file)
        (throw e)))))
