(ns creatr.classification.frames
  (:require [clojure.java.shell :refer [sh]]
            [clojure.java.io :as io]
            [clojure.string :as st]
            [creatr.classification.cv :as cv]))

(defn- parse-ffmpeg-timestamps [stderr]
  (->> (st/split stderr #"\n")
       (keep (fn [line]
               (when (st/includes? line "pts_time")
                 (some-> (re-find #"pts_time:(\d+\.?\d*)" line)
                         second
                         Double/parseDouble))))
       (sort)
       vec))

(defn- get-duration [inp]
  (let [result (sh "ffprobe"
                   "-v" "error"
                   "-show_entries" "format=duration"
                   "-of" "default=noprint_wrappers=1:nokey=1"
                   inp)]
    (if (zero? (:exit result))
      (Double/parseDouble (st/trim (:out result)))
      (throw (ex-info "FFprobe error getting duration" {:err (:err result)})))))

(defn- classify-segment [metrics]
  (if (empty? metrics)
    :static
    (let [avg-mag (/ (reduce + (map :mag metrics)) (count metrics))
          avg-ang-std (/ (reduce + (map :ang-std metrics)) (count metrics))]
      ;; Thresholds:
      ;; Magnitude < 1.0 -> Static (very little movement)
      ;; Magnitude >= 1.0 AND Angle StdDev < 40.0 -> Pan/Zoom (coherent motion)
      ;; Else -> Action (chaotic motion)
      (cond
        (< avg-mag 1.0) :static
        (and (< avg-mag 2.5) (> avg-ang-std 80.0)) :static
        (and (< avg-mag 5.5) (> avg-ang-std 110.0)) :static
        (< avg-ang-std 50.0) :pan
        :else :action))))

(defn detect-changes
  "Returns a vector of timestamps (seconds) where scene score > threshold."
  [inp threshold]
  (let [result (sh "ffmpeg"
                   "-i" inp
                   "-vf" (format "select='gt(scene,%s)',showinfo" threshold)
                   "-f" "null"
                   "-")]
    (if (zero? (:exit result))
      (parse-ffmpeg-timestamps (:err result))
      (throw (ex-info "FFmpeg error detecting changes" {:err (:err result)})))))

(defn smart-sample
  "Analyzes video to find optimal sampling timestamps based on shot classification."
  [inp]
  (let [input-path inp
        duration (get-duration input-path)
        cuts (-> (detect-changes input-path 0.3)
                 (conj 0.0 duration)
                 distinct
                 sort)

        flow-data (cv/analyze-flow input-path)

        segments (partition 2 1 cuts)]

    (println "Classifying" (count segments) "segments...")

    (vec (map
          (fn [[start end]]
            (let [seg-duration (- end start)
                  seg-metrics (filter #(and (>= (:ts %) start) (< (:ts %) end)) flow-data)
                  classification (classify-segment seg-metrics)
                  avg-mag (if (seq seg-metrics) (/ (reduce + (map :mag seg-metrics)) (count seg-metrics)) 0.0)
                  avg-var (if (seq seg-metrics) (/ (reduce + (map :ang-std seg-metrics)) (count seg-metrics)) 0.0)]

              (println (format "Segment %.1f-%.1fs: %s (Mag: %.2f, Var: %.2f)"
                               start end classification avg-mag avg-var))

              {:type classification
               :start start
               :end end
               :duration seg-duration
               :motion {:mean-mag avg-mag :var avg-var}
               :timestamps (cond
                             (< seg-duration 1.5)
                             [(+ start (/ seg-duration 2.0))]

                             (or (= classification :static) (= classification :pan))
                             [(+ start (/ seg-duration 2.0))]

                             (= classification :action)
                             [(+ start 0.5) (- end 0.5)]

                             :else
                             [(+ start (/ seg-duration 2.0))])}))
          segments))))

(defn extract-frames [inp]
  (let [input-path (if (.isAbsolute (io/file inp)) inp (str "inputs/" inp))
        filename (-> (io/file inp)
                     .getName
                     (st/split #"\.")
                     first)
        output-dir (io/file "outputs")
        segments (smart-sample inp)]

    (when-not (.exists output-dir)
      (.mkdirs output-dir))

    (let [total-frames (reduce + (map (comp count :timestamps) segments))]
      (println "Extracting" total-frames "frames based on smart sampling..."))

    (loop [segs segments
           global-idx 0
           results []]
      (if (empty? segs)
        results
        (let [seg (first segs)
              timestamps (:timestamps seg)
              outputs (map-indexed
                       (fn [i t]
                         (let [idx (+ global-idx i)
                               out-file (str "outputs/" filename "_smart_" (format "%03d" idx) ".jpg")]
                           (sh "ffmpeg"
                               "-ss" (str t)
                               "-i" input-path
                               "-vframes" "1"
                               "-vf" "scale=1920:-1"
                               "-q:v" "2"
                               "-y"
                               out-file)
                           out-file))
                       timestamps)]
          (recur (rest segs)
                 (+ global-idx (count timestamps))
                 (conj results (assoc seg :outputs (vec outputs)))))))))

(comment
  (extract-frames "luum.MP4")
  (extract-frames "food_pan.MOV"))
