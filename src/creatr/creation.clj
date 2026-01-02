(ns creatr.creation
  (:require [clojure.java.shell :refer [sh]]
            [clojure.java.io :as io]
            [next.jdbc :as jdbc]
            [cheshire.core :as json]
            [creatr.services.db :as db]
            [clojure.string :as st]))

(defn- ensure-dir [path]
  (let [f (io/file path)]
    (when-not (.exists f) (.mkdirs f))
    path))

(defn prepare-sequence
  "Maps match-segments results to a sequence of clip specifications."
  [match-results]
  (let [match-ids (keys match-results)
        ;; 1. Get match segments to determine order and ideal duration
        match-segs (jdbc/execute! db/db-spec
                                  ["SELECT id, start_time, end_time 
                                    FROM match_segment 
                                    WHERE id = ANY(?)
                                    ORDER BY start_time ASC"
                                   (int-array match-ids)])

        ;; 2. Get top source for each match (first ID in the list)
        source-ids (mapv #(first (get match-results (:match_segment/id %))) match-segs)

        sources (jdbc/execute! db/db-spec
                               ["SELECT id, file_path, motion 
                                 FROM source_media 
                                 WHERE id = ANY(?)"
                                (int-array source-ids)])

        sources-map (zipmap (map :source_media/id sources) sources)]

    (mapv (fn [m-seg s-id]
            (let [src (get sources-map s-id)
                  motion (if (string? (:source_media/motion src))
                           (json/parse-string (:source_media/motion src) true)
                           (:source_media/motion src))

                  ;; Source segment boundaries
                  src-start (:start motion)
                  src-end (:end motion)
                  src-dur (- src-end src-start)

                  ;; Target duration
                  ideal-dur (- (:match_segment/end_time m-seg)
                               (:match_segment/start_time m-seg))]

              {:filename (str "inputs/" (:source_media/file_path src))
               :ideal-duration ideal-dur
               :video-duration src-dur
               :source-start src-start}))
          match-segs
          source-ids)))

(defn- process-segment
  "Trims a clip to the ideal duration from the center, re-encoding to standard format."
  [idx {:keys [filename ideal-duration video-duration]} temp-dir]
  (let [use-full? (<= video-duration ideal-duration)
        start (if use-full? 0.0 (/ (- video-duration ideal-duration) 2.0))
        duration (if use-full? video-duration ideal-duration)
        out-file (str temp-dir "/seg_" (format "%03d" idx) ".mp4")]

    ;; We re-encode to ensure all segments have identical streams for concatenation
    ;; Target: 1920x1080, H.264, AAC, 44.1kHz
    (let [cmd ["ffmpeg" "-y"
               "-ss" (str start)
               "-i" filename
               "-t" (str duration)
               "-vf" "scale=1920:1080:force_original_aspect_ratio=decrease,pad=1920:1080:(ow-iw)/2:(oh-ih)/2"
               "-c:v" "libx264" "-preset" "fast" "-crf" "23"
               "-c:a" "aac" "-ar" "44100" "-ac" "2"
               out-file]
          result (apply sh cmd)]

      (if (zero? (:exit result))
        out-file
        (throw (ex-info "FFmpeg processing failed" {:err (:err result) :cmd cmd}))))))

(defn create-video
  "Assembles a final video from a vector of clip maps.
   clips: [{:filename \"path\" :ideal-duration 3.0 :video-duration 5.0} ...]"
  [clips output-filename]
  (let [out-dir (ensure-dir "outputs/final")
        temp-dir (ensure-dir "outputs/temp_build")
        final-path (str out-dir "/" output-filename)
        concat-list-path (str temp-dir "/concat_list.txt")]

    (println "Preparing to assemble" (count clips) "clips...")

    ;; 1. Process/Trim each clip
    (let [processed-files (map-indexed
                           (fn [i clip]
                             (println (format "[%d/%d] Processing: %s (%.1fs / %.1fs)"
                                              (inc i) (count clips)
                                              (:filename clip)
                                              (:ideal-duration clip)
                                              (:video-duration clip)))
                             (process-segment i clip temp-dir))
                           clips)]

      ;; 2. Create Concat List
      ;; FFmpeg concat requires absolute paths or relative to the list file. 
      ;; Using absolute paths is safer here.
      (spit concat-list-path
            (st/join "\n" (map #(str "file '" (.getAbsolutePath (io/file %)) "'") processed-files)))

      ;; 3. Concatenate
      (println "Concatenating segments to" final-path "...")
      (let [result (sh "ffmpeg" "-y"
                       "-f" "concat"
                       "-safe" "0"
                       "-i" concat-list-path
                       "-c" "copy"
                       final-path)]

        (if (zero? (:exit result))
          (do
            (println "Success! Video saved to:" final-path)
            ;; 4. Cleanup Temps
            (doseq [f processed-files] (io/delete-file f true))
            (io/delete-file concat-list-path true))

          (throw (ex-info "FFmpeg concatenation failed" {:err (:err result)})))))))

(comment
  (create-video [{:filename "inputs/source_content/food_pan.MOV"
                  :ideal-duration 2.0
                  :video-duration 5.0}
                 {:filename "inputs/source_content/luum.MP4"
                  :ideal-duration 3.0
                  :video-duration 10.0}]
                "test_render.mp4"))
