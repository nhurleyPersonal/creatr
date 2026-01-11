(ns creatr.creation
  (:require
   [clojure.java.shell :refer [sh]]
   [clojure.java.io :as io]
   [cheshire.core :as json]
   [creatr.classification.cv :as cv]
   [creatr.services.storage :as storage]
   [clojure.string :as st])
  (:import [org.postgresql.util PGobject]))

(defn- parse-json [v]
  (cond
    (string? v) (json/parse-string v true)
    (instance? PGobject v) (json/parse-string (.getValue v) true)
    (map? v) v
    :else nil))

(defn- ensure-local-file
  "Ensures a video file is present locally. If URI is gs://, downloads it."
  [uri]
  (if (st/starts-with? uri "gs://")
    (let [filename (last (st/split uri #"/"))
          tmp-dir (io/file "tmp/inputs")
          _ (when-not (.exists tmp-dir) (.mkdirs tmp-dir))
          local-file (io/file tmp-dir filename)]
      (when-not (.exists local-file)
        (println "Downloading segment" uri "to" (.getPath local-file))
        (storage/download-file uri (.getPath local-file)))
      (.getAbsolutePath local-file))
    ;; Fallback for local testing
    (let [f (io/file uri)]
      (if (.exists f)
        (.getAbsolutePath f)
        (str "inputs/" uri)))))

(defn- get-val [m k]
  (or (get m (keyword "source_media" (name k)))
      (get m k)))

(defn prepare-sequence
  "Transforms the match list into a sequence of clip specs.
   matches: vector of {:segment ... :candidate ...}
   total-duration: desired total length of the video in seconds."
  [matches total-duration]
  (println "Preparing sequence from" (count matches) "matches...")

  (let [valid-matches (filter (fn [{:keys [candidate]}]
                                (and candidate
                                     (:source_media/file_path candidate)
                                     (or (:parsed-motion candidate)
                                         (parse-json (:source_media/motion candidate)))))
                              matches)]

    (loop [ms valid-matches
           accumulated-time 0.0
           results []]
      (if (empty? ms)
        results
        (let [{:keys [segment candidate]} (first ms)

              ;; Dynamic Duration Calculation:
              ;; Distribute the REMAINING time based on the REMAINING weights.
              ;; This ensures that if a previous clip was clamped (too short),
              ;; the lost time is redistributed to future clips.
              remaining-time (max 0.0 (- total-duration accumulated-time))
              remaining-weight (reduce + (map #(get-in % [:segment :rel-duration] 0.05) ms))
              current-weight (get segment :rel-duration 0.05)

              target-dur (if (pos? remaining-weight)
                           (* (/ current-weight remaining-weight) remaining-time)
                           0.0)

              file-uri (:source_media/file_path candidate)
              file-path (ensure-local-file file-uri)

              motion (or (:parsed-motion candidate)
                         (parse-json (:source_media/motion candidate)))

              src-start (double (get motion :start 0.0))
              src-end (double (get motion :end 0.0))
              src-dur (- src-end src-start)

              ;; Clamp to source availability
              use-dur (min target-dur src-dur)

              ;; Trim logic
              trim-start (if (> (- src-dur use-dur) 1.0)
                           (do
                             (println "  Scanning" file-path "for best" use-dur "s...")
                             (cv/find-best-trim file-path use-dur))
                           (let [center (+ src-start (/ src-dur 2.0))
                                 raw-start (- center (/ use-dur 2.0))]
                             (max src-start (min raw-start (- src-end use-dur)))))]

          (recur (rest ms)
                 (+ accumulated-time use-dur)
                 (conj results {:filename file-path
                                :trim-start trim-start
                                :duration use-dur})))))))

(defn create-video
  "Stitches clips together using ffmpeg.
   user-id: Owner of the output video
   clips: vector of {:filename :trim-start :duration}
   output-filename: desired filename (e.g. final.mp4)"
  [user-id clips output-filename]
  (let [out-dir (io/file "outputs/final")
        _ (when-not (.exists out-dir) (.mkdirs out-dir))
        safe-filename (if (st/ends-with? output-filename ".mp4")
                        output-filename
                        (str (st/replace output-filename #"\.[^.]+$" "") ".mp4"))
        final-path (str "outputs/final/" safe-filename)
        list-file (io/file out-dir "concat_list.txt")]

    (println "Processing" (count clips) "clips into" final-path "...")

    (let [processed-files
          (map-indexed
           (fn [idx clip]
             (let [temp-file (str "outputs/final/temp_" idx ".mp4")

                   src-res (sh "ffprobe" "-v" "error" "-show_entries" "format=duration" "-of" "default=noprint_wrappers=1:nokey=1" (:filename clip))
                   src-total (try (Double/parseDouble (st/trim (:out src-res))) (catch Exception _ -1.0))]

               (sh "ffmpeg"
                   "-ss" (str (:trim-start clip))
                   "-t" (str (:duration clip))
                   "-i" (:filename clip)
                   "-c:v" "libx264" "-pix_fmt" "yuv420p" "-preset" "ultrafast"
                   "-vf" "scale=1920:1080:force_original_aspect_ratio=decrease,pad=1920:1080:(ow-iw)/2:(oh-ih)/2"
                   "-r" "30"
                   "-c:a" "aac" "-ar" "44100" "-ac" "2"
                   "-y"
                   temp-file)

               (let [probe (sh "ffprobe" "-v" "error" "-show_entries" "format=duration" "-of" "default=noprint_wrappers=1:nokey=1" temp-file)
                     actual (try (Double/parseDouble (st/trim (:out probe))) (catch Exception _ 0.0))]
                 (println (format "  [%d] %s (SrcTotal: %.2fs) (Req: %.2fs -> Act: %.2fs) @ %.2fs"
                                  idx (:filename clip) src-total (:duration clip) actual (:trim-start clip))))

               temp-file))
           clips)]

      (spit list-file (st/join "\n" (map #(str "file '" (.getName (io/file %)) "'") processed-files)))

      (println "Concatenating...")
      (sh "ffmpeg"
          "-f" "concat"
          "-safe" "0"
          "-i" (.getAbsolutePath list-file)
          "-c" "copy"
          "-y"
          final-path)

      (doseq [f processed-files] (io/delete-file f true))
      (io/delete-file list-file true)

      (println "Video created locally:" final-path)

      (when user-id
        (let [uri (storage/store-target-video user-id final-path)]
          (println "Upload complete:" uri))))))

(comment
  (let [dir (io/file "outputs/final")
        files (->> (file-seq dir)
                   (filter #(st/starts-with? (.getName %) "temp_"))
                   (sort-by #(.getName %)))]
    (println "Checking durations for" (count files) "temp files...")
    (doseq [f files]
      (let [res (sh "ffprobe" "-v" "error" "-show_entries" "format=duration" "-of" "default=noprint_wrappers=1:nokey=1" (.getAbsolutePath f))
            dur (try (Double/parseDouble (st/trim (:out res)))
                     (catch Exception _ -1.0))]
        (println (.getName f) "->" dur)))))
