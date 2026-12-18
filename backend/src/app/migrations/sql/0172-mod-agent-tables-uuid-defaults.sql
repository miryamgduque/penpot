-- Migration: Replace the uuid_generate_v4() defaults of the agent tables with
-- gen_random_uuid(), as 0152 did for the older tables.
--
-- Fresh databases no longer have the uuid-ossp extension, so these tables are
-- now created with gen_random_uuid(). This brings databases that created them
-- earlier to the same default.

ALTER TABLE design_skill       ALTER COLUMN id SET DEFAULT gen_random_uuid();
ALTER TABLE profile_skill      ALTER COLUMN id SET DEFAULT gen_random_uuid();
ALTER TABLE team_skill         ALTER COLUMN id SET DEFAULT gen_random_uuid();
ALTER TABLE file_agent_change  ALTER COLUMN id SET DEFAULT gen_random_uuid();
ALTER TABLE profile_mcp_server ALTER COLUMN id SET DEFAULT gen_random_uuid();
ALTER TABLE team_recipe        ALTER COLUMN id SET DEFAULT gen_random_uuid();
ALTER TABLE ai_endpoint        ALTER COLUMN id SET DEFAULT gen_random_uuid();
