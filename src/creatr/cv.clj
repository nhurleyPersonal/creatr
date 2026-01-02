
(ns creatr.cv
  (:import [org.bytedeco.javacv FFmpegFrameGrabber OpenCVFrameConverter$ToMat]
           [org.bytedeco.opencv.opencv_core Mat MatVector Size]
           [org.bytedeco.opencv.global opencv_core opencv_imgproc opencv_video]))

(def default-flow-params
  {:width 256
   :pyr-scale 0.5
   :levels 3
   :winsize 15
   :iterations 3
   :poly-n 5
   :poly-sigma 1.2
   :flags 0})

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
