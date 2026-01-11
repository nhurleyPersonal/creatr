(ns creatr.timeline.swizzle
  (:require [clojure.pprint :as pp]
            [fastmath.vector :as v]))

(def op-weights
  {:keep   0.45
   :delete 0.15
   :merge  0.20
   :split  0.10
   :insert 0.10})

(def beat-duration-weights
  {"hook"      1.15
   "establish" 1.15
   "showcase"  1.3
   "human"     1.2
   "flow"      1.0
   "detail"    0.85
   "calm"      0.6
   "accent"    0.4})

(def critical-beats #{"hook" "establish"})
(def filler-beats ["accent" "calm" "detail"])

(def embedding-keys
  [:content_embedding
   :style_embedding])

;; --- Logic ---

(defn- weighted-choice [weights]
  (let [total (reduce + (vals weights))
        r (rand total)]
    (loop [[op w] (first weights)
           remaining (rest weights)
           acc 0]
      (if (< r (+ acc w))
        op
        (recur (first remaining) (rest remaining) (+ acc w))))))

(defn- critical? [seg]
  (or (contains? critical-beats (:beat seg))
      (> (:energy seg 0) 0.85)
      (> (:salience seg 0) 80)))

(defn- compatible? [s1 s2]
  (or (= (:beat s1) (:beat s2))
      (and (= (:beat s1) "flow") (= (:beat s2) "showcase"))
      (and (= (:beat s1) "showcase") (= (:beat s2) "detail"))
      (and (= (:beat s1) "detail") (= (:beat s2) "calm"))))

(defn- blend-embeddings [s1 s2]
  (let [sal1 (double (:salience s1 50))
        sal2 (double (:salience s2 50))
        eng1 (double (:energy s1 0.5))
        eng2 (double (:energy s2 0.5))

        score1 (* sal1 eng1)
        score2 (* sal2 eng2)
        total (+ score1 score2)

        w1 (if (zero? total) 0.5 (/ score1 total))
        w2 (if (zero? total) 0.5 (/ score2 total))

        conf1 (:semantic_confidence s1 1.0)
        conf2 (:semantic_confidence s2 1.0)
        new-conf (* (max conf1 conf2) 0.85)]

    (reduce (fn [acc k]
              (if (and (get s1 k) (get s2 k))
                (let [v1 (get s1 k)
                      v2 (get s2 k)
                      ;; (v1 * w1) + (v2 * w2)
                      weighted (v/add (v/mult v1 w1) (v/mult v2 w2))]
                  (assoc acc k (v/normalize weighted)))
                acc))
            {:semantic_confidence new-conf}
            embedding-keys)))

(defn- interpolate-embeddings [prev next]
  (let [conf1 (:semantic_confidence prev 1.0)
        conf2 (:semantic_confidence next 1.0)
        new-conf (* (min conf1 conf2) 0.6)]
    (reduce (fn [acc k]
              (if (and (get prev k) (get next k))
                ;; Formula: normalize(prev + next) * 0.5
                (let [sum (v/add (get prev k) (get next k))
                      norm (v/normalize sum)]
                  (assoc acc k (v/mult norm 0.5)))
                acc))
            {:semantic_confidence new-conf}
            embedding-keys)))

(defn- make-filler [prev next]
  (let [base {:beat (rand-nth filler-beats)
              :secondary_beat nil
              :salience (rand-int 20)
              :energy (+ 0.1 (rand 0.2))
              :rel-duration 0.05
              :generated true}
        semantics (if (and prev next)
                    (interpolate-embeddings prev next)
                    {})]
    (merge base semantics)))

(defn- merge-segments [s1 s2]
  (let [base (merge s1
                    {:secondary_beat (:beat s2)
                     :salience (max (:salience s1) (:salience s2))
                     :energy (/ (+ (:energy s1) (:energy s2)) 2.0)
                     :rel-duration (* (+ (:rel-duration s1 0.0) (:rel-duration s2 0.0)) 0.75)
                     :merged true})
        semantics (blend-embeddings s1 s2)]
    (merge base semantics)))

(defn- split-segment [seg]
  (let [half-dur (/ (:rel-duration seg 0.0) 2.0)
        s1 (assoc seg :salience (- (:salience seg) 10) :split true :rel-duration half-dur)
        s2 (assoc seg :salience (- (:salience seg) 10) :split true :rel-duration half-dur)]
    [s1 s2]))

(defn- segment-priority [seg]
  (let [beat (:beat seg)
        energy (double (:energy seg 0.0))
        beat-base (case beat
                    "accent" 0.0
                    "calm" 10.0
                    "detail" 20.0
                    40.0)]
    (+ beat-base energy)))

(defn- pare-down [segments limit]
  (if (or (nil? limit) (<= (count segments) limit))
    segments
    (let [indexed (map-indexed vector segments)
          sorted (sort-by (comp segment-priority second) indexed)
          drop-count (- (count segments) limit)
          drop-indices (set (map first (take drop-count sorted)))]
      (vec (keep-indexed (fn [i seg]
                           (when-not (contains? drop-indices i)
                             seg))
                         segments)))))

(defn- normalize-durations [segments]
  (if (empty? segments)
    segments
    (let [weighted-durs (map (fn [s]
                               (* (:rel-duration s 0.05)
                                  (get beat-duration-weights (:beat s) 1.0)))
                             segments)
          total-weight (reduce + weighted-durs)]
      (if (zero? total-weight)
        segments
        (mapv (fn [s w]
                (assoc s :rel-duration (/ w total-weight)))
              segments weighted-durs)))))

(defn swizzle-timeline
  "Takes a vector of beat segments and stochastically modifies structure
   based on editorial rules (keep, delete, merge, split, insert).
   Optional hard-count limits the maximum number of segments."
  [segments & [hard-count]]
  (println (mapv #(:rel-duration %) segments))
  (let [swizzled
        (loop [remaining segments
               result []]
          (if (empty? remaining)
            result
            (let [current (first remaining)
                  next-seg (second remaining)
                  op (weighted-choice op-weights)]

              (cond
                ;; --- DELETE ---
                (and (= op :delete) (not (critical? current)))
                (recur (rest remaining) result)

                ;; --- MERGE ---
                (and (= op :merge)
                     next-seg
                     (compatible? current next-seg))
                (recur (drop 2 remaining)
                       (conj result (merge-segments current next-seg)))

                ;; --- SPLIT ---
                (and (= op :split) (> (:salience current 0) 60))
                (recur (rest remaining)
                       (into result (split-segment current)))

                ;; --- INSERT ---
                (= op :insert)
                (let [prev (peek result)
                      filler (make-filler (or prev current) (or next-seg current))]
                  (recur (rest remaining)
                         (conj result current filler)))

                ;; --- KEEP ---
                :else
                (recur (rest remaining)
                       (conj result current))))))]
    (-> swizzled
        (pare-down hard-count)
        (normalize-durations))))
