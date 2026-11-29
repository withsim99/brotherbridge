- name: Configure .env with Firebase REST credentials
        env:
          GOOGLE_SERVICES_JSON_B64: ${{ secrets.GOOGLE_SERVICES_JSON_B64 }}
        run: |
          if [ ! -f .env ] && [ -f .env.example ]; then
            cp .env.example .env
          fi
          touch .env

          if [ -n "${GOOGLE_SERVICES_JSON_B64}" ]; then
            GS_JSON=$(printf '%s' "${GOOGLE_SERVICES_JSON_B64}" | tr -d '\r\n' | base64 --decode)
            PROJECT_ID=$(printf '%s' "$GS_JSON" | jq -r '.project_info.project_id // empty')
            API_KEY=$(printf '%s' "$GS_JSON" | jq -r '.client[0].api_key[0].current_key // empty')

            if [ -z "$PROJECT_ID" ] || [ -z "$API_KEY" ]; then
              echo "::error::Failed to extract project_id or api_key from GOOGLE_SERVICES_JSON_B64."
              exit 1
            fi

            sed -i '/^FIREBASE_PROJECT_ID=/d;/^FIREBASE_API_KEY=/d' .env
            {
              echo "FIREBASE_PROJECT_ID=${PROJECT_ID}"
              echo "FIREBASE_API_KEY=${API_KEY}"
            } >> .env
          fi
