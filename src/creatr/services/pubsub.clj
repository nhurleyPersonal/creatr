(ns creatr.services.pubsub
  (:require [cheshire.core :as json])
  (:import [com.google.cloud.pubsub.v1 Publisher Subscriber MessageReceiver AckReplyConsumer]
           [com.google.pubsub.v1 PubsubMessage ProjectTopicName ProjectSubscriptionName]
           [com.google.protobuf ByteString]))

(def project-id
  (or (System/getProperty "GCP_PROJECT_ID")
      (System/getenv "GCP_PROJECT_ID")))

(defn publish!
  "Publishes a message to a Pub/Sub topic.
   `message-data` can be a map (will be JSON encoded) or a string.
   Returns the Message ID."
  [topic-id message-data]
  (let [topic-name (ProjectTopicName/of project-id topic-id)
        publisher (-> (Publisher/newBuilder topic-name) .build)
        json-payload (if (string? message-data)
                       message-data
                       (json/generate-string message-data))
        data (ByteString/copyFromUtf8 json-payload)
        pubsub-message (-> (PubsubMessage/newBuilder)
                           (.setData data)
                           (.build))]
    (try
      (let [future (.publish publisher pubsub-message)]
        (.get future)) ;; Blocks until published
      (finally
        (.shutdown publisher)))))

(defn listen!
  "Starts an asynchronous subscriber for a specific subscription ID.
   `handler-fn` receives the parsed payload (map or string).
   Returns the Subscriber instance (call .stopAsync to stop)."
  [subscription-id handler-fn]
  (let [subscription-name (ProjectSubscriptionName/of project-id subscription-id)
        receiver (reify MessageReceiver
                   (receiveMessage [_ message consumer]
                     (let [body (.toStringUtf8 (.getData message))
                           payload (try (json/parse-string body true)
                                        (catch Exception _ body))]
                       (try
                         (handler-fn payload)
                         (.ack consumer)
                         (catch Exception e
                           (println "Error processing message:" e)
                           (.nack consumer))))))
        subscriber (-> (Subscriber/newBuilder subscription-name receiver)
                       (.build))]
    (.startAsync subscriber)
    subscriber))

(comment
  (publish! "creatr-file-uploads" {:event "TEST_UPLOAD" :file "test.jpg"})

  (def sub (listen! "creatr-file-uploads-sub"
                    (fn [msg]
                      (println "Received:" msg))))

  (.stopAsync sub))
