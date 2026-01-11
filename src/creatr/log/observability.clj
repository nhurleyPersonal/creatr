(ns creatr.log.observability
  (:require [clojure.pprint :as pp]
            [clojure.string :as st]))

(defn print-candidate-analysis
  "Prints a summary of candidate clips found for a query."
  [query candidates]
  (println "\n========================================================")
  (println "QUERY ANALYSIS")
  (println "Query:" query)
  (println "Found:" (count candidates) "candidates")
  (println "========================================================")

  (if (empty? candidates)
    (println "No candidates found.")
    (let [rows (map (fn [c]
                      {:id (:source_media/id c)
                       :sim (format "%.3f" (double (:similarity c)))
                       :beat (str (:beat c) (when (:secondary_beat c) (str "/" (:secondary_beat c))))
                       :energy (format "%.2f" (double (:energy c)))
                       :showcase (apply str (take 100 (:source_media/intended_showcase c)))
                       :content (apply str (take 100 (:source_media/factual_content c)))
                       :file (:source_media/file_path c)})
                    candidates)]
      (pp/print-table [:id :sim :beat :energy :file :showcase :content] rows))))
