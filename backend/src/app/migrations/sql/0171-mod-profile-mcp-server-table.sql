-- A server can be connected by signing in with the service (OAuth) instead
-- of with a fixed token. Its tokens and the client it registered are kept in
-- `oauth`, encrypted like a provider key (`enc:v1:<jwe>`) and never sent to a
-- client; `oauth_status` is what the settings show: 'pending' until the
-- sign-in completes, 'connected', or 'expired' when it can no longer be
-- refreshed.
ALTER TABLE profile_mcp_server
  ADD COLUMN auth_kind text NOT NULL DEFAULT 'token',
  ADD COLUMN oauth text NULL,
  ADD COLUMN oauth_status text NULL,
  ADD COLUMN oauth_expires_at timestamptz NULL;
