(ns creatr.core
  (:require [clojure.java.shell :refer [sh]]
            [clojure.java.io :as io]
            [clojure.string :as st]
            [creatr.services.embeddings :as e]
            [creatr.classification.pipeline :as p]
            [clojure.pprint :as pp]
            [creatr.classification.scoring :as s]
            [creatr.ingest :as ingest]
            [creatr.timeline.swizzle :as swizz]
            [creatr.services.llm :as llm]))

(defn load-env []
  (let [env-file (io/file ".env")]
    (when (.exists env-file)
      (doseq [line (st/split (slurp env-file) #"\n")]
        (let [[k v] (st/split line #"=" 2)]
          (when (and k v)
            (System/setProperty (st/trim k) (st/trim v))))))))

(load-env)
(def api-key (System/getProperty "ANTHROPIC_KEY"))

(comment
  (def anthropic-api-key (System/getProperty "ANTHROPIC_KEY"))
  (def openai-key (System/getProperty "OPENAI_KEY"))
  (def result (p/analyze-video api-key "luum.MP4"))

  (clojure.pprint/pprint (:summary result))
  (clojure.pprint/pprint  (:segments result)))

(comment
  (def anthropic-key (System/getProperty "ANTHROPIC_KEY"))
  (def openai-key (System/getProperty "OPENAI_KEY"))
  (def svc (llm/llm-service anthropic-key))
  (def video-id 2)
  (ingest/ingest-target-content anthropic-key openai-key)
  (ingest/ingest-source-content anthropic-key openai-key)
  (def beated (s/classify-video-beats svc video-id))

  (def timeline-new (swizz/swizzle-timeline beated))
  (s/get-video-timeline timeline-new)
  (keys (first timeline-new))
  (println (count beated) (count timeline-new)))
