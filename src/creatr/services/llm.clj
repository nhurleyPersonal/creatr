(ns creatr.services.llm
  (:require [clojure.java.io :as io]
            [clj-http.client :as http]
            [cheshire.core :as json]
            [clojure.string :as st])
  (:import [java.util Base64]))

;; --- Shared Helpers ---

(defn- get-prompt [name]
  (try
    (-> (io/resource (str "prompts/" name ".txt"))
        slurp
        st/trim)
    (catch Exception _
      (throw (ex-info (str "Could not load prompt: " name) {:name name})))))

(defn- file->base64 [path]
  (let [file (io/file path)
        bytes (java.nio.file.Files/readAllBytes (.toPath file))]
    (.encodeToString (Base64/getEncoder) bytes)))

(defn- get-mime-type [path]
  (if (st/ends-with? (st/lower-case path) ".png") "image/png" "image/jpeg"))

(defn- parse-json-from-text [text]
  (when text
    (let [match (re-find #"(?s)(\[.*\]|\{.*\})" text)
          json-str (or (if (vector? match) (first match) match) text)]
      (try
        (json/parse-string json-str true)
        (catch Exception e
          (println "Error parsing JSON from LLM:" (.getMessage e) "\n\n\n" text)
          nil)))))

;; --- Anthropic Implementation ---

(defn- make-anthropic-image-block [path]
  {:type "image"
   :source {:type "base64"
            :media_type (get-mime-type path)
            :data (file->base64 path)}})

(defn- send-anthropic [api-key payload]
  (try
    (let [response (http/post "https://api.anthropic.com/v1/messages"
                              {:headers {"x-api-key" api-key
                                         "anthropic-version" "2023-06-01"
                                         "content-type" "application/json"}
                               :body (json/generate-string payload)
                               :as :json
                               :throw-exceptions true})]
      (:body response))
    (catch Exception e
      (throw (ex-info "Anthropic API Error"
                      {:status (:status (ex-data e))
                       :body (:body (ex-data e))}
                      e)))))

(defn- extract-anthropic-text [response]
  (->> (:content response)
       (filter #(= (:type %) "text"))
       first
       :text))

(defn- extract-anthropic-json [response]
  (parse-json-from-text (extract-anthropic-text response)))

(defn- anthropic-payload [model prompt content-blocks]
  {:model model
   :max_tokens 2048
   :messages [{:role "user"
               :content (if (vector? content-blocks)
                          (vec (concat content-blocks [{:type "text" :text prompt}]))
                          (str prompt "\n" content-blocks))}]})

(defn anthropic-service [api-key]
  (let [model "claude-sonnet-4-5-20250929"]
    {:describe-images
     (fn [paths]
       (let [blocks (map make-anthropic-image-block paths)
             payload (anthropic-payload model (get-prompt "describe-image") blocks)]
         (extract-anthropic-json (send-anthropic api-key payload))))

     :describe-segment-action
     (fn [data]
       (let [json-data (json/generate-string data {:pretty true})
             payload (anthropic-payload model (get-prompt "describe-segment") json-data)]
         (extract-anthropic-json (send-anthropic api-key payload))))

     :rank-salience
     (fn [data]
       (let [json-data (json/generate-string data {:pretty true})
             payload (anthropic-payload model (get-prompt "salience") json-data)]
         (extract-anthropic-json (send-anthropic api-key payload))))

     :summarize-video
     (fn [data]
       (let [json-data (json/generate-string data {:pretty true})
             payload (anthropic-payload model (get-prompt "summary") json-data)]
         (extract-anthropic-json (send-anthropic api-key payload))))

     :classify-beats
     (fn [data]
       (let [json-data (json/generate-string data {:pretty true})
             payload (anthropic-payload model (get-prompt "beat-classification") json-data)]
         (extract-anthropic-json (send-anthropic api-key payload))))

     :classify-candidate-beats
     (fn [data]
       (let [json-data (json/generate-string data {:pretty true})
             payload (anthropic-payload model (get-prompt "candidate-beat-classification") json-data)]
         (extract-anthropic-json (send-anthropic api-key payload))))}))

;; --- Z.ai (OpenAI Compatible) Implementation ---

(defn- make-z-image-block [path]
  (let [b64 (file->base64 path)
        mime (get-mime-type path)]
    {:type "image_url"
     :image_url {:url (str "data:" mime ";base64," b64)}}))

(defn- send-z [api-key payload]
  (try
    (let [response (http/post "https://api.z.ai/api/paas/v4/chat/completions"
                              {:headers {"Authorization" (str "Bearer " api-key)
                                         "Content-Type" "application/json"}
                               :body (json/generate-string payload)
                               :as :json
                               :throw-exceptions true})]
      (:body response))
    (catch Exception e
      (throw (ex-info (str "Z.ai API Error" e)
                      {:status (:status (ex-data e))
                       :body (:body (ex-data e))}
                      e)))))

(defn- extract-z-text [response]
  (-> response :choices first :message :content))

(defn- extract-z-json [response]
  (parse-json-from-text (extract-z-text response)))

(defn- z-payload [model prompt content-blocks]
  {:model model
   :messages [{:role "user"
               :content (if (vector? content-blocks)
                          (vec (concat content-blocks [{:type "text" :text prompt}]))
                          (str prompt "\n" content-blocks))}]})

(defn z-service [api-key]
  (let [vis-model "glm-4.6v"
        text-model "glm-4.6"]
    {:describe-images
     (fn [paths]
       (let [blocks (mapv make-z-image-block paths)
             payload (z-payload vis-model (get-prompt "describe-image") blocks)]
         (extract-z-json (send-z api-key payload))))

     :describe-segment-action
     (fn [data]
       (let [json-data (json/generate-string data {:pretty true})
             payload (z-payload text-model (get-prompt "describe-segment") json-data)]
         (extract-z-json (send-z api-key payload))))

     :rank-salience
     (fn [data]
       (let [json-data (json/generate-string data {:pretty true})
             payload (z-payload text-model (get-prompt "salience") json-data)]
         (extract-z-json (send-z api-key payload))))

     :summarize-video
     (fn [data]
       (let [json-data (json/generate-string data {:pretty true})
             payload (z-payload text-model (get-prompt "summary") json-data)]
         (extract-z-json (send-z api-key payload))))

     :classify-beats
     (fn [data]
       (let [json-data (json/generate-string data {:pretty true})
             payload (z-payload text-model (get-prompt "beat-classification") json-data)]
         (extract-z-json (send-z api-key payload))))

     :classify-candidate-beats
     (fn [data]
       (let [json-data (json/generate-string data {:pretty true})
             payload (z-payload text-model (get-prompt "candidate-beat-classification") json-data)]
         (extract-z-json (send-z api-key payload))))}))

;; Legacy alias for backward compatibility (optional)
(def llm-service anthropic-service)
