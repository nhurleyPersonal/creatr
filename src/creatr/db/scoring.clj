(ns creatr.db.scoring
  (:require [creatr.db.core :as db]
            [next.jdbc :as jdbc]))

(defn find-candidates
  "Finds candidates based on cosine similarity to the provided content and style embeddings.
   similarity = (content_sim * (1 - style_weight)) + (style_sim * style_weight).
   Optional argument [folder-id]: if provided, restricts search to that folder."
  [content-vec-str style-vec-str style-weight threshold folder-id]
  (let [w-style (double style-weight)
        w-content (- 1.0 w-style)

        base-sql "SELECT id, file_path,
                           (motion->>'start')::float as start_time,
                           (motion->>'end')::float as end_time,
                           salience,
                           motion,
                           factual_content,
                           intended_showcase,
                           aesthetic,
                           setting_context,
                           cinematography,
                           activity_state,
                           
                           content_embedding,
                           style_embedding,

                           (
                             ((1 - (content_embedding <=> ?::vector)) * ?) +
                             (COALESCE((1 - (style_embedding <=> ?::vector)), 0) * ?)
                           ) as similarity
                    FROM source_media
                    WHERE (
                             ((1 - (content_embedding <=> ?::vector)) * ?) +
                             (COALESCE((1 - (style_embedding <=> ?::vector)), 0) * ?)
                          ) > ?"

        final-sql (if folder-id
                    (str base-sql " AND folder_id = ? ORDER BY similarity DESC")
                    (str base-sql " ORDER BY similarity DESC"))

        params (if folder-id
                 [final-sql content-vec-str w-content style-vec-str w-style content-vec-str w-content style-vec-str w-style threshold folder-id]
                 [final-sql content-vec-str w-content style-vec-str w-style content-vec-str w-content style-vec-str w-style threshold])]

    (jdbc/execute! (db/get-db-spec) params)))
