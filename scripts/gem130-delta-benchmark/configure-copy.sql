-- Isolated restored source tables are static. Do not let their initial post-
-- restore autovacuum compete with the representation being measured. Native
-- autovacuum stays enabled for the NEW delta/cache tables used by the experiment.
DO $$ DECLARE source RECORD; BEGIN
  FOR source IN SELECT n.nspname,c.relname,c.reltoastrelid
      FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
      WHERE n.nspname='public' AND c.relkind='r'
  LOOP
    EXECUTE format('ALTER TABLE %I.%I SET (autovacuum_enabled=false%s)',
        source.nspname,source.relname,
        CASE WHEN source.reltoastrelid<>0 THEN ',toast.autovacuum_enabled=false' ELSE '' END);
  END LOOP;
END $$;
ALTER SYSTEM RESET autovacuum;
SELECT pg_reload_conf();
VACUUM (ANALYZE);
