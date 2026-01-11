(ns creatr.classification.cv
  (:import [org.bytedeco.javacpp Loader] ;; Add Loader
           [org.bytedeco.javacv FFmpegFrameGrabber OpenCVFrameConverter$ToMat]
           [org.bytedeco.opencv.opencv_core Mat MatVector Size]
           [org.bytedeco.opencv.opencv_saliency StaticSaliencyFineGrained]
           [org.bytedeco.opencv.global opencv_core opencv_imgproc opencv_video opencv_saliency]))

(def default-flow-params
  {:width 256
   :pyr-scale 0.5
   :levels 3
   :winsize 15
   :iterations 3
   :poly-n 5
   :poly-sigma 1.2
   :flags 0})

(Loader/load org.bytedeco.opencv.global.opencv_core)
(Loader/load org.bytedeco.opencv.global.opencv_saliency)

(defn- normalize-series [values]
  (let [max-val (apply max (cons 0.001 values))]
    (mapv #(/ % max-val) values)))

(defn scan-video-quality
  "Scans video and returns frame-level scores for motion and saliency.
   Returns a vector of {:ts :motion :saliency}."
  [inp-path]
  (let [grabber (doto (FFmpegFrameGrabber. inp-path)
                  (.setAudioStream Integer/MAX_VALUE)
                  (.setOption "allowed_media_types" "video"))
        converter (OpenCVFrameConverter$ToMat.)
        saliency-detector (StaticSaliencyFineGrained/create)]

    (try
      (.start grabber)
      (let [w 256
            h (int (* (/ (.getImageHeight grabber) (.getImageWidth grabber)) w))
            size (Size. w h)]

        (loop [prev-gray nil
               results []
               frame-idx 0]
          (let [frame (.grabImage grabber)]
            (if (or (nil? frame) (nil? (.image frame)))
              (do
                (when prev-gray (.release prev-gray))
                results)

              ;; Analyze every 3rd frame for speed
              (if (not (zero? (mod frame-idx 3)))
                (recur prev-gray results (inc frame-idx))

                (let [mat (.convert converter frame)]
                  (if (nil? mat)
                    (recur prev-gray results (inc frame-idx))
                    (let [small (new Mat)
                          gray (new Mat)
                          saliency-map (new Mat)]

                      ;; 1. Resize for speed
                      (opencv_imgproc/resize mat small size)
                      (opencv_imgproc/cvtColor small gray opencv_imgproc/COLOR_BGR2GRAY)

                      ;; 2. Saliency Score
                      (.computeSaliency saliency-detector small saliency-map)
                      (let [sal-mean (.get (opencv_core/mean saliency-map) 0)]

                        ;; 3. Motion Score
                        (let [motion-score
                              (if (nil? prev-gray)
                                0.0
                                (let [flow (new Mat)]
                                  (opencv_video/calcOpticalFlowFarneback
                                   prev-gray gray flow 0.5 3 15 3 5 1.2 0)
                                  (let [chans (new MatVector)
                                        _ (opencv_core/split flow chans)
                                        mag (new Mat)
                                        _ (opencv_core/cartToPolar (.get chans 0) (.get chans 1) mag (new Mat) true)
                                        m-val (.get (opencv_core/mean mag) 0)]
                                    (.release flow)
                                    (.close chans)
                                    (.release mag)
                                    m-val)))]

                          (.release small)
                          (.release saliency-map)
                          (when prev-gray (.release prev-gray))

                          (recur gray
                                 (conj results {:ts (/ (.getTimestamp grabber) 1000000.0)
                                                :motion motion-score
                                                :saliency sal-mean})
                                 (inc frame-idx))))))))))))
      (catch Exception e
        (println "CV Scan Error:" (.getMessage e))
        [])
      (finally
        (try (.stop grabber) (catch Exception _))
        (try (.release grabber) (catch Exception _))))))

(defn find-best-trim
  "Calculates the optimal start time for a clip of target-duration.
   Weights: alpha (motion), beta (saliency)."
  [inp-path target-duration & {:keys [alpha beta] :or {alpha 0.6 beta 0.4}}]
  (let [scores (scan-video-quality inp-path)]
    (if (empty? scores)
      0.0
      (let [last-ts (:ts (last scores))
            first-ts (:ts (first scores))
            total-dur (- last-ts first-ts)]

        (if (<= total-dur target-duration)
          0.0
          (let [motions (normalize-series (map :motion scores))
                saliencies (normalize-series (map :saliency scores))

                combined (mapv (fn [m s t] {:score (+ (* alpha m) (* beta s)) :ts t})
                               motions saliencies (map :ts scores))]

            (loop [idx 0
                   best-score -1.0
                   best-start 0.0]
              (if (>= idx (count combined))
                best-start
                (let [start-node (nth combined idx)
                      start-ts (:ts start-node)]

                  (if (> (+ start-ts target-duration) last-ts)
                    (if (neg? best-score) 0.0 best-start)

                    (let [window-nodes (take-while #(<= (- (:ts %) start-ts) target-duration)
                                                   (subvec combined idx))

                          window-score (reduce + (map :score window-nodes))
                          avg-score (if (seq window-nodes) (/ window-score (count window-nodes)) 0.0)]

                      (if (> avg-score best-score)
                        (recur (inc idx) avg-score start-ts)
                        (recur (inc idx) best-score best-start)))))))))))))

(defn analyze-flow
  "Scans video and returns a sequence of flow metrics per analyzed frame.
   Returns [{:ts seconds :mag double :ang-std double} ...]"
  [inp-path & [opts]]
  (let [opts (merge default-flow-params opts)
        grabber (doto (FFmpegFrameGrabber. inp-path)
                  (.setAudioStream Integer/MAX_VALUE)
                  (.setOption "allowed_media_types" "video"))
        converter (OpenCVFrameConverter$ToMat.)]

    (try
      (.start grabber)
      (let [w 256
            h (int (* (/ (.getImageHeight grabber) (.getImageWidth grabber)) w))
            size (Size. w h)]

        (println "Analyzing Optical Flow for" inp-path "...")

        (loop [prev-gray nil
               metrics []
               frame-idx 0]
          (let [frame (.grabImage grabber)]
            (if (or (nil? frame) (nil? (.image frame)))
              (do
                (when prev-gray (.release prev-gray))
                metrics)

              ;; Analyze every 5th frame (approx 5-6 fps analysis)
              (if (not (zero? (mod frame-idx 5)))
                (recur prev-gray metrics (inc frame-idx))

                (let [mat (.convert converter frame)]
                  (if (nil? mat)
                    (recur prev-gray metrics (inc frame-idx))
                    (let [small (new Mat)
                          gray (new Mat)]

                      (opencv_imgproc/resize mat small size)
                      (opencv_imgproc/cvtColor small gray opencv_imgproc/COLOR_BGR2GRAY)
                      (.release small) ;; Release intermediate

                      (if (nil? prev-gray)
                        (recur gray metrics (inc frame-idx))
                        (let [flow (new Mat)
                              _ (opencv_video/calcOpticalFlowFarneback
                                 prev-gray gray flow
                                 (:pyr-scale opts)
                                 (:levels opts)
                                 (:winsize opts)
                                 (:iterations opts)
                                 (:poly-n opts)
                                 (:poly-sigma opts)
                                 (:flags opts))

                              chans (new MatVector)
                              _ (opencv_core/split flow chans)
                              mag (new Mat)
                              ang (new Mat)
                              _ (opencv_core/cartToPolar (.get chans 0) (.get chans 1) mag ang true)

                              mean-val (opencv_core/mean mag)
                              mean-mag (.get mean-val 0)

                              mean-ang-mat (new Mat)
                              std-ang-mat (new Mat)
                              _ (opencv_core/meanStdDev ang mean-ang-mat std-ang-mat)
                              ang-std (.get (.createIndexer std-ang-mat) 0 0)

                              ts (/ (.getTimestamp grabber) 1000000.0)]

                          (.release prev-gray)
                          (.release flow)
                          (.close chans)
                          (.release mag)
                          (.release ang)
                          (.release mean-ang-mat)
                          (.release std-ang-mat)

                          (recur gray
                                 (conj metrics {:ts ts :mag mean-mag :ang-std ang-std})
                                 (inc frame-idx))))))))))))
      (catch Exception e
        (println "CV Error:" (.getMessage e))
        [])
      (finally
        (try (.stop grabber) (catch Exception _))
        (try (.release grabber) (catch Exception _))))))
