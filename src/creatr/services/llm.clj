(ns creatr.services.llm
  (:require [clojure.java.io :as io]
            [clj-http.client :as http]
            [cheshire.core :as json]
            [clojure.string :as st])
  (:import [java.util Base64]))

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

(defn- make-image-block [path]
  (let [b64 (file->base64 path)
        media-type (if (st/ends-with? (st/lower-case path) ".png") "image/png" "image/jpeg")]
    {:type "image"
     :source {:type "base64"
              :media_type media-type
              :data b64}}))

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

(defn- describe-image-payload [image-paths]
  {:model "claude-sonnet-4-5-20250929"
   :max_tokens 1024
   :messages [{:role "user"
               :content (vec (concat (map make-image-block image-paths)
                                     [{:type "text"
                                       :text (get-prompt "describe-image")}]))}]})

(defn- describe-segment-action-payload [segment-data]
  {:model "claude-sonnet-4-5-20250929"
   :max_tokens 1024
   :messages [{:role "user"
               :content (str (get-prompt "describe-segment") "\n"
                             (json/generate-string segment-data {:pretty true}))}]})

(defn- rank-salience-payload [segments-data]
  {:model "claude-sonnet-4-5-20250929"
   :max_tokens 1024
   :messages [{:role "user"
               :content (str (get-prompt "salience") "\n"
                             (json/generate-string segments-data {:pretty true}))}]})

(defn- summarize-video-payload [segments-data]
  {:model "claude-sonnet-4-5-20250929"
   :max_tokens 1024
   :messages [{:role "user"
               :content (str (get-prompt "summary") "\n"
                             (json/generate-string segments-data {:pretty true}))}]})

(defn llm-service [api-key]
  {:describe-images (fn [image-paths]
                      (let [payload (describe-image-payload image-paths)]
                        (send-anthropic api-key payload)))
   :describe-segment-action (fn [segment-data]
                              (let [payload (describe-segment-action-payload segment-data)]
                                (send-anthropic api-key payload)))
   :rank-salience (fn [segments-data]
                    (let [payload (rank-salience-payload segments-data)]
                      (send-anthropic api-key payload)))
   :summarize-video (fn [segments-data]
                      (let [payload (summarize-video-payload segments-data)]
                        (send-anthropic api-key payload)))})

(defn extract-text [response]
  (->> (:content response)
       (filter #(= (:type %) "text"))
       first
       :text))

(defn extract-perceptions [response]
  (let [text (extract-text response)
        json-str (or (re-find #"(?s)\[.*\]" text) text)]
    (try
      (json/parse-string json-str)
      (catch Exception e
        (println "Error parsing perceptions JSON:" (.getMessage e))
        [text]))))
