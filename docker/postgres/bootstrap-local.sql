-- Disposable Compose database only. Run after Flyway V7 with the local OIDC subject.
BEGIN;
INSERT INTO workspaces(workspace_id,name,status) VALUES ('ws_1','Local demo','ACTIVE') ON CONFLICT DO NOTHING;
INSERT INTO workspace_tenants(workspace_id,tenant_id,display_name,status)
VALUES ('ws_1','ten_1','Local customer','ACTIVE') ON CONFLICT DO NOTHING;
INSERT INTO principals(principal_id,issuer,subject,principal_kind,display_name)
VALUES ('usr_1','http://localhost:8180/realms/translator',:'subject','HUMAN','Local administrator')
ON CONFLICT (principal_id) DO NOTHING;
INSERT INTO workspace_memberships(workspace_id,principal_id,role,status)
VALUES ('ws_1','usr_1','WORKSPACE_ADMIN','ACTIVE') ON CONFLICT DO NOTHING;
INSERT INTO tenant_memberships(workspace_id,tenant_id,principal_id,role,pii_tier,status)
VALUES ('ws_1','ten_1','usr_1','ANALYST','MASKED','ACTIVE') ON CONFLICT DO NOTHING;
INSERT INTO feature_definitions(feature_key,description,default_enabled)
VALUES ('discovery.schema_sync','Discovery',false),('query.engine_inspection','Plan inspection',false)
ON CONFLICT DO NOTHING;
INSERT INTO workspace_features(workspace_id,feature_key,enabled)
VALUES ('ws_1','discovery.schema_sync',true),('ws_1','query.engine_inspection',true) ON CONFLICT DO NOTHING;

-- Fixture only. The reader can access just the sample tables.
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='local_demo_reader') THEN
        CREATE ROLE local_demo_reader LOGIN PASSWORD 'demo_only';
    END IF;
END $$;
CREATE TABLE IF NOT EXISTS public.sample_orders(order_id text PRIMARY KEY, tenant_id text NOT NULL,
    status text NOT NULL, order_total numeric(12,2) NOT NULL);
CREATE TABLE IF NOT EXISTS public.sample_lines(line_id text PRIMARY KEY, tenant_id text NOT NULL, order_id text NOT NULL);
GRANT SELECT ON public.sample_orders, public.sample_lines TO local_demo_reader;
INSERT INTO connection_profiles(workspace_id,connection_id,engine,dialect,endpoint_uri,sharing_policy,status)
VALUES ('ws_1','pg_local','POSTGRES','POSTGRES','jdbc:postgresql://localhost:5432/translator','DEDICATED_CREDENTIALS','ACTIVE')
ON CONFLICT DO NOTHING;
INSERT INTO workspace_credentials(workspace_id,connection_id,credential_id,secret_ref)
VALUES ('ws_1','pg_local','metadata','local:local_demo_reader:demo_only') ON CONFLICT DO NOTHING;
INSERT INTO tenant_credentials(workspace_id,tenant_id,connection_id,credential_id,secret_ref)
VALUES ('ws_1','ten_1','pg_local','reader','local:local_demo_reader:demo_only') ON CONFLICT DO NOTHING;
COMMIT;
