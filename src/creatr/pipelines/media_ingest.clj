(ns creatr.pipelines.media-ingest
  (:require [creatr.services.pubsub :as pubsub]
            [creatr.services.storage :as storage]
            [creatr.classification.pipeline :as p]
            [clojure.string :as st])
  (:import [java.util.concurrent Semaphore]))

(defn- determine-storage-type [folder-name]
  (cond
    (st/includes? (st/lower-case folder-name) "input") :source
    (st/includes? (st/lower-case folder-name) "target") :match
    :else :source))

(defn- extract-folder-info
  "Parses path: usr/{user-id}/{folder-name}/..."
  [object-name]
  (let [parts (st/split object-name #"/")]
    (when (and (>= (count parts) 3)
               (= "usr" (first parts)))
      {:user-id (nth parts 1)
       :folder-name (nth parts 2)})))

(defn run-for-file? [object-name]
  (or
   (st/includes? (st/lower-case object-name) "output/")
   (not (st/starts-with? object-name "usr/"))))

(defonce ^:private processing-semaphore (Semaphore. 3 true))

(defn- process-message! [msg]
  (println "Received Pub/Sub message:" (:name msg))
  (let [bucket (:bucket msg)
        object-name (:name msg)]
    (cond
      (run-for-file? object-name)
      (println "Skipping internal/system file:" object-name)

      (and bucket object-name)
      (if (and bucket object-name)
        (let [uri (str "gs://" bucket "/" object-name)
              {:keys [user-id folder-name]} (extract-folder-info object-name)]

          (cond
            (not (storage/exists? uri))
            (println "File does not exist in storage (skipping):" uri)

            (not (and user-id folder-name))
            (println "Could not extract user-id or folder-name from path:" object-name)

            :else
            (let [storage-type (determine-storage-type folder-name)

                  pipeline-folder-name (if (= storage-type :match) "" folder-name)
                  z-key (System/getProperty "Z_API")
                  openai-key (System/getProperty "OPENAI_KEY")]

              (println "Triggering pipeline for User:" user-id "Folder:" folder-name "URI:" uri)
              (try
                (try
                  (.acquire processing-semaphore)
                  (try
                    (p/process-video z-key openai-key user-id pipeline-folder-name uri storage-type)
                    (finally
                      (.release processing-semaphore)))
                  (catch Exception e
                    (println "ERROR in pipeline:" (.getMessage e))
                    (println "Dropping message to prevent infinite retry loop.")))
                (catch Exception e
                  (println "ERROR in pipeline:" (.getMessage e))
                  (println "Dropping message to prevent infinite retry loop."))))))
        (println "Invalid message format: missing bucket or name")))))

(defn start! []
  (println "Starting worker...")
  (pubsub/listen! "creatr-file-uploads-sub" process-message!))

(comment

  (start!))
