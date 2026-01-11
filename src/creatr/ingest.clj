(ns creatr.ingest
  (:require [clojure.java.io :as io]
            [clojure.string :as st]
            [creatr.classification.pipeline :as p]))

(defn- video-file? [f]
  (let [name (st/lower-case (.getName f))]
    (or (st/ends-with? name ".mp4")
        (st/ends-with? name ".mov"))))

(defn- get-relative-path
  "Returns path relative to inputs/ directory"
  [f]
  (let [inputs-dir (io/file "inputs")
        inputs-path (.getAbsolutePath inputs-dir)
        file-path (.getAbsolutePath f)]
    (if (st/starts-with? file-path inputs-path)
      (subs file-path (inc (count inputs-path)))
      (.getName f))))

(defn ingest-source-content
  "Scans inputs/source_content for video files and processes them as :source media."
  [anthropic-key openai-key]
  (let [root (io/file "inputs/source_content")]
    (if-not (.exists root)
      (println "Directory inputs/source_content does not exist.")

      (let [files (->> (file-seq root)
                       (filter video-file?)
                       (sort-by #(.getName %)))]

        (println "Found" (count files) "source videos to ingest.")

        (doseq [f files]
          (let [rel-path (get-relative-path f)]
            (println "\n========================================================")
            (println "Ingesting:" rel-path)
            (println "========================================================")
            (try
              (p/process-video anthropic-key openai-key rel-path :source)
              (catch Exception e
                (println "ERROR processing" rel-path ":" (.getMessage e))))))))))

(defn ingest-target-content
  "Scans inputs/source_content for video files and processes them as :source media."
  [anthropic-key openai-key]
  (let [root (io/file "inputs/target_content")]
    (if-not (.exists root)
      (println "Directory inputs/target_content does not exist.")

      (let [files (->> (file-seq root)
                       (filter video-file?)
                       (sort-by #(.getName %)))]

        (println "Found" (count files) "source videos to ingest.")

        (doseq [f files]
          (let [rel-path (get-relative-path f)]
            (println "\n========================================================")
            (println "Ingesting:" rel-path)
            (println "========================================================")
            (try
              (p/process-video anthropic-key openai-key rel-path :match)
              (catch Exception e
                (println "ERROR processing" rel-path ":" (.getMessage e))))))))))
