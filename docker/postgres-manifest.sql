-- Stream a canonical ordering into a digest without printing mailbox content.
-- Include empty tables and sequence state, even when nextval has never run.
SET timezone = 'UTC';
SET datestyle = 'ISO, YMD';
SET intervalstyle = 'postgres';
SET bytea_output = 'hex';
SELECT format('SELECT %L, count(*) FROM %I.%I', tablename, schemaname, tablename)
FROM pg_tables WHERE schemaname = 'public' ORDER BY tablename COLLATE "C"
\gexec
SELECT format(
    'SELECT encode(sha256(convert_to(row_to_json(t)::text, ''UTF8'')), ''hex'') AS digest
       FROM %I.%I AS t ORDER BY 1', schemaname, tablename)
FROM pg_tables WHERE schemaname = 'public' ORDER BY tablename COLLATE "C"
\gexec
SELECT format('SELECT %L, last_value, is_called FROM %I.%I', sequencename, schemaname, sequencename)
FROM pg_sequences WHERE schemaname = 'public' ORDER BY sequencename COLLATE "C"
\gexec
SELECT rolpassword FROM pg_authid WHERE rolname = 'inboxbridge';
