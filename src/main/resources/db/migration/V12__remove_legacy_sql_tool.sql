-- The legacy chat tool could execute model-generated SQL directly against the application database.
-- It is no longer supported; remove its registry metadata on upgraded deployments.
DELETE FROM mcp_tool WHERE function_name = 'query_enterprise_db';
