-- All outbound capabilities require explicit workspace enablement and a tenant credential.
INSERT INTO feature_definitions(feature_key,description,default_enabled) VALUES
 ('ai.openai','OpenAI provider',false),('ai.anthropic','Anthropic provider',false),
 ('ai.intent','Structured intent',false),('ai.description','Column drafting',false),
 ('ai.embedding','Vector indexing and search',false),('ai.analytics','Experimental agents',false)
ON CONFLICT DO NOTHING;
CREATE INDEX provider_reservations ON quota_reservations(workspace_id,tenant_id,operation,window_key,status);
