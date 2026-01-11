
(ns creatr.services.storage
  (:require [clojure.java.io :as io]
            [clojure.string :as st])
  (:import [com.google.cloud.storage StorageOptions BlobId BlobInfo Storage Storage$BlobTargetOption]
           [java.nio.file Files Paths]))

(defn get-bucket-name []
  (or (System/getProperty "GCP_STORAGE_BUCKET")
      (System/getenv "GCP_STORAGE_BUCKET")))

(def storage
  (-> (StorageOptions/getDefaultInstance)
      (.getService)))

(defn- get-content-type [file]
  (or (Files/probeContentType (.toPath file))
      "application/octet-stream"))

(defn- validate-direction! [direction]
  (when-not (#{:input :output} direction)
    (throw (ex-info "Direction must be :input or :output" {:direction direction}))))

(defn- upload-blob
  "Internal helper to upload a local file to a specific blob path."
  [blob-path file-path content-type]
  (let [blob-id (BlobId/of (get-bucket-name) blob-path)
        blob-info (-> (BlobInfo/newBuilder blob-id)
                      (.setContentType content-type)
                      (.build))
        file-bytes (Files/readAllBytes (.toPath (io/file file-path)))]
    (.create storage blob-info file-bytes (make-array Storage$BlobTargetOption 0))
    (str "gs://" (get-bucket-name) "/" blob-path)))

(defn store-file
  "Uploads a file to Google Cloud Storage.
   root: :usr or :sys
   path construction:
     :usr -> usr/{user-id}/{folder-name}/{direction}/{filename}
     :sys -> sys/{folder-name}/{direction}/{filename}
   Returns: gs:// URI string"
  [root user-id folder-name direction file-to-store]
  (validate-direction! direction)
  (let [file (io/file file-to-store)
        filename (.getName file)
        blob-path (case root
                    :usr (str "usr/" user-id "/" folder-name "/" (name direction) "/" filename)
                    :sys (str "sys/" folder-name "/" (name direction) "/" filename))
        blob-id (BlobId/of (get-bucket-name) blob-path)
        blob-info (-> (BlobInfo/newBuilder blob-id)
                      (.setContentType (get-content-type file))
                      (.build))
        file-bytes (Files/readAllBytes (.toPath file))]

    (.create storage blob-info file-bytes (make-array Storage$BlobTargetOption 0))

    (str "gs://" (get-bucket-name) "/" blob-path)))

(defn download-file
  "Downloads a file from a gs:// URI to a local destination path."
  [uri dest-path]
  (if (st/starts-with? uri "gs://")
    (let [parts (st/split (subs uri 5) #"/" 2)
          bucket (first parts)
          blob-path (second parts)
          _ (println (str "BLOB BUCKET AND PATH: " bucket blob-path))
          blob-id (BlobId/of bucket blob-path)
          blob (.get storage blob-id)]

      (if blob
        (do
          (.downloadTo blob (Paths/get dest-path (into-array String [])))
          dest-path)
        (throw (ex-info "File not found in storage" {:uri uri}))))
    (throw (ex-info "Invalid URI format. Expected gs://..." {:uri uri}))))

(defn delete-file
  "Deletes a file from storage given its gs:// URI."
  [uri]
  (if (st/starts-with? uri "gs://")
    (let [parts (st/split (subs uri 5) #"/" 2)
          bucket (first parts)
          blob-path (second parts)
          blob-id (BlobId/of bucket blob-path)]
      (.delete storage blob-id))
    (throw (ex-info "Invalid URI format. Expected gs://..." {:uri uri}))))

(defn exists?
  "Checks if a file exists in storage given its gs:// URI."
  [uri]
  (if (st/starts-with? uri "gs://")
    (let [parts (st/split (subs uri 5) #"/" 2)
          bucket (first parts)
          blob-path (second parts)
          blob-id (BlobId/of bucket blob-path)]
      (some? (.get storage blob-id)))
    false))

(defn store-target-video
  "Uploads a generated video to usr/{user-id}/outputs/{filename}.
   Returns the gs:// URI."
  [user-id local-file-path]
  (let [file (io/file local-file-path)
        filename (.getName file)
        blob-path (str "usr/" user-id "/outputs/" filename)]
    (println "Storing target video to" blob-path)
    (upload-blob blob-path local-file-path "video/mp4")))

(comment (println (get-bucket-name)))
