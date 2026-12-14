INSERT INTO principals(principal_id,issuer,subject,principal_kind,display_name)
  VALUES ('peer','http://localhost:8180/realms/translator','peer','HUMAN','Peer');
INSERT INTO tenant_memberships(workspace_id,tenant_id,principal_id,role,pii_tier,status)
  VALUES ('ws_1','ten_1','peer','ANALYST','MASKED','ACTIVE');
UPDATE feature_definitions SET default_enabled=true WHERE feature_key IN ('ai.intent','ai.openai','ai.anthropic');
INSERT INTO provider_configs(workspace_id,provider_id,provider,endpoint_url)
  SELECT workspace_id,'chat','OPENAI','https://api.openai.com/v1' FROM workspaces;
INSERT INTO tenant_provider_credentials(workspace_id,tenant_id,provider_id,secret_ref)
  SELECT workspace_id,tenant_id,'chat','env:TRANSLATOR_AI_OPENAI' FROM workspace_tenants;
INSERT INTO llm_routes(workspace_id,route_id,version,task_kind,provider_id,model_id,deadline_seconds)
  SELECT workspace_id,'INTENT',1,'INTENT','chat','replay-v1',15 FROM workspaces;
