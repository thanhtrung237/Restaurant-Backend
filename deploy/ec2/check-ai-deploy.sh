#!/usr/bin/env bash
set -Eeuo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")"

compose=(docker compose --env-file .env.ec2 -f compose.yaml)
"${compose[@]}" config --quiet
"${compose[@]}" ps mysql backend

printf '\nAI schema (missing objects are listed below)\n'
missing=$("${compose[@]}" exec -T mysql sh -ec '
    export MYSQL_PWD="$MYSQL_PASSWORD"
    exec mysql --batch --skip-column-names -u"$MYSQL_USER" "$MYSQL_DATABASE"
' <<'SQL'
SELECT CONCAT('Missing table: ', required.name)
FROM (
    SELECT 'ai_conversation' AS name UNION ALL SELECT 'ai_message'
    UNION ALL SELECT 'ai_pending_action' UNION ALL SELECT 'dish_image_generation_quota'
    UNION ALL SELECT 'anomaly_investigation' UNION ALL SELECT 'anomaly_agent_daily_quota'
) AS required
LEFT JOIN information_schema.TABLES AS actual
    ON actual.TABLE_SCHEMA = DATABASE() AND actual.TABLE_NAME = required.name
WHERE actual.TABLE_NAME IS NULL;
SELECT 'Missing column: dish.ai_image'
WHERE NOT EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'dish' AND COLUMN_NAME = 'ai_image'
);
SQL
)
printf '%s\n' "${missing:-Required AI tables and dish.ai_image are present.}"

printf '\nBackend environment (values hidden)\n'
"${compose[@]}" exec -T backend sh -ec '
    for name in GEMINI_API_KEY AI_ASSISTANT_ENABLED AI_ASSISTANT_MODEL GEMINI_MODEL \
        GEMINI_IMAGE_API_KEY GEMINI_IMAGE_MODEL GEMINI_IMAGE_DAILY_LIMIT \
        OPENAI_IMAGE_API_KEY OPENAI_IMAGE_MODEL ANOMALY_AGENT_ENABLED \
        ANOMALY_AGENT_SCHEDULER_ENABLED SEPAY_WEBHOOK_SECRET SEPAY_ACCOUNT_NUMBER; do
        if [ -n "$(printenv "$name")" ]; then
            printf "%s: set\n" "$name"
        else
            printf "%s: unset or empty\n" "$name"
        fi
    done
'
[[ -z "$missing" ]]
