(ns creatr.services.embeddings
  (:require [clj-http.client :as http]
            [cheshire.core :as json]))

(defn get-embedding
  "Generates a 1536-dim vector for the given text using OpenAI."
  [api-key text]
  (try
    (let [response (http/post "https://api.openai.com/v1/embeddings"
                              {:headers {"Authorization" (str "Bearer " api-key)
                                         "Content-Type" "application/json"}
                               :body (json/generate-string {:input text
                                                            :model "text-embedding-3-small"})
                               :as :json
                               :throw-exceptions true})]
      (-> response :body :data first :embedding))
    (catch Exception e
      (println "Error generating embedding:" (.getMessage e))
      nil)))
