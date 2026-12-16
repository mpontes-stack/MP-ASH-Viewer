# MP-ASH-Viewer

Fork of [akardapolov/ASH-Viewer](https://github.com/akardapolov/ASH-Viewer) (discontinued upstream): a Swing desktop
app that samples active sessions of Oracle / PostgreSQL every second, stores them locally (Berkeley DB) and shows
them live (Top Activity, "Agora" tabs) and as history (History, Comparar). Work happens on branch `main`
(called `melhorias-ui` until 2026-10-29).

The owner is a DBA, not a Java developer: explain in Portuguese and plain terms, present a plan (and the SQL that
will run against the monitored databases) before big features, and let them test each stage before committing.

## Build and run

```bash
mvn -q -o package -DskipTests        # from the repo root; offline `install` fails (plugin resolution)
# app: ashv/target/ashv-4.0-SNAPSHOT-jar-with-dependencies.jar  (needs bc-fips-1.0.2.4.jar next to it)
```

- Modules: `jfreechart-fse` (patched JFreeChart: mouse-release selection listeners, `IDetailPanel`), `egantt`
  (gantt + `org.rtv.Options` wait class colors), `ashv` (the app).
- Java source level is **11** (no records, no switch expressions, no `var` in lambdas...), even if the JDK is newer.
- There are almost no unit tests (`ashv/src/test`). Changes are checked with headless programs (below) and by the
  owner in the real app.

## Architecture (ashv)

- `Main` → `Languages.apply` → `Themes.apply` → Dagger (`config.dagger.MainComponent`) → `gui.MainWindow`.
- `gui/connect/ConnectToDbArea`: connection dialog (connections tree, theme and language combos, "Import
  history..."). Connection configs are YAML files in `configuration/` (password encrypted); history per connection in
  `database/<connection name>/`. A connection without URL opens offline (history only), and one without a stored
  password must not fail (imported histories have neither).
- `profile/*`: one `IProfile` per database type. `OracleSE` builds its own ASH from `v$session` every second (most
  connections use it); `OracleEE` reads `v$active_session_history` (on CPU, wait class / event come empty: treat
  as CPU); `Postgres*` reads `pg_stat_activity`.
- `core/processing/GetFromRemoteAndStore`: the collection loop (+ manual `reconnect()`).
- `store/*`: Berkeley DB (`MainData` = one sample: a matrix of int ids; strings and big numbers live in
  dictionaries `ParameterString` / `ParameterDouble`; `ConvertManager` turns ids back into values). History
  aggregates in `store/entity/olap` (15 s and 1 min). SQL texts cached in `ParamStringString` (`core/sqltext`:
  `SqlTexts` is read by every tooltip; `SqlTextCapture` saves the texts of the collected SQL_IDs every 10 min).
- `core/filter/AshFilter` (global filter, AND between columns, OR inside one, `!COL` exclusions) and
  `AshFilter.Matcher` (not thread safe: one per task). `FilteredAshLoader` rebuilds charts from raw samples.
- `gui/MonitorDbPanel`: builds the tabs. `gui/compare` + `core/compare/PeriodComparison`: "Comparar" tab.
  `gui/snapshot/SnapshotPanel`: "Agora" tabs. `gui/admin` + `core/admin`: "Admin" tab
  (`HistoryStore`: disk usage and purge; `AutoPurge`: "Keep (days)" per connection in Preferences
  `MP-ASH-Viewer/retain`; `HistoryBackup`: export / import of a period as a .zip that holds a ready Berkeley DB;
  `TaskProgress`: progress bar with cancel). `gui/lock`: lock tree. `gui/util/Themes`: light / dark / classic.
- Tabs: `MonitorDbPanel` adds them in this order: Top Activity, History, Compare, Now: Sessions, Now: Resources,
  Now: OS (`SnapshotPanel.Page.OS` + `OsView`: deltas of `v$osstat` between refreshes), Admin (offline: History, Compare, Admin). Every tab and sub tab has a drawn icon (`gui/custom/TabIcon`).
- Look: `gui/util/Ui.title` for blue section titles and `Ui.highlight` for bars apart from the background (filter
  bar); use them in new screens instead of new colors.
- Column lists of Group by, Compare by and Add filter: `gui/util/ColumnGroups.setItems` (group titles that can not
  be chosen, short descriptions in gray); a new column goes in its group in `ColumnGroups.GROUPS`.
- UI texts through `config.Labels`: `messages.properties` in **English** (the default, also used for any missing
  key) and `messages_pt.properties` in Portuguese (UTF-8). `gui/util/Languages` applies the language chosen in the
  connection dialog (or the system one) at startup: texts, `Locale.setDefault` (number and date formats, date
  pickers). Technical terms stay in English in both (Top Activity, History, ASH Report, Raw data, wait class...).

## Rules that are easy to break

- **Line endings:** some sources are CRLF (e.g. `Options.java`, `RawDataTable.java`, `ConfigurationManager.java`,
  `ConfigProfile.java`), others LF. Keep each file's style: use the Edit tool or Python with `newline=''`, and check
  `git diff --ignore-cr-at-eol --stat` against `git diff --stat` before committing.
- **ASH query columns are append-only** (`OracleSE.sqlTextAsh`): stored samples are read by column position.
  New columns go at the end; `ConfigurationManager.isAppendedOnly` upgrades existing configs and rows stored before
  show the new columns as empty. Never reorder or remove columns.
- **Cost on production:** the queries run every second on production databases. Keep additions cheap (columns of
  `v$session`, scalar lookups by key) and explain the cost before adding anything. Today OracleSE also reads
  `SQL_EXEC_ID`, the plan of the running child (`v$sql` by sql_id + child_number) and `PLSQL_ENTRY`
  (`plsql_entry_object_id.plsql_entry_subprogram_id`; names from `dba_procedures` in `core/plsql/PlsqlNames`, once
  per package, off the EDT); `SqlTextCapture` reads
  `v$sql` every 10 min in batches of 100 SQL_IDs, with `program_id` / `program_line#`: the PL/SQL source of the SQL
  (`core/plsql/PlsqlSource`: `dba_objects` + declarations in `dba_source` once per package body), kept in
  `ParamStringString` under the key `PLSQL_SRC:<sql_id>` (value `object_id|line|name`, "" = not PL/SQL;
  `|old` when the package changed after the cursor's first parse: `program_line#` is of that parse, so only
  OWNER.PACKAGE is kept and it is read again later). In the CDB root, SQL of PDBs gets no source.
  The same run reads `v$sqlstats` (executions, elapsed, CPU, buffer gets summed per SQL_ID) for the SQL_IDs of the
  last 30 minutes of samples (`core/sqlstats/SqlStats`), kept as one `SqlStatsSnap` per reading (key = time of the
  last sample, database clock). Differences between readings are the real "Execs" / "Time/exec" of Top sql, Compare
  (by SQL_ID) and SQL details; "≥" when an interval is unknown (SQL first read, cursor reloaded, gap > 25 min).
  Purge and history export / import include the readings.
  `PLSQL_SOURCE` (`PlsqlSource.COLUMN`) is a column that is not collected: `AshFilter.Matcher.column(name)` returns a
  marker column whose `getValue` maps the SQL_ID of the row to its source; use `matcher.column` instead of looking up
  the column profiles where Group by, Compare by and the filters read values.
- **PDB:** many monitored databases are PDBs, where some `v$` views are empty (`v$resource_limit`) or show only the
  PDB. Check new `v$` queries inside the PDB and in the CDB (the test database is a PDB; `/ as sysdba` in the
  container is the CDB).
- **Small heap:** end users run the app with `-Xmx128m` or `-Xmx256m`. The Berkeley DB cache is 50% of the heap;
  histories opened for a task (Admin) use 24 MB. Test heavy operations with `-Xmx128m`.
- **Berkeley DB:** one environment per folder per process (the open connection uses `StoreManager`'s; others are
  opened read only or for the task and closed). Stores use deferred write: `sync()` after changes. Deleting does
  not free disk space until `cleanLog()` + checkpoint. Dictionary entities use DPL sequences: when copying
  entities with their ids, advance the sequences of the target (see `HistoryBackup`).
- **Preferences:** the node `ASH-Viewer` holds connection secrets; app settings of this fork go in `MP-ASH-Viewer`.
- **Colors in SwingX tables:** `JXTable` resets renderer colors; use `ColorHighlighter` (see `ComparePanel`).
  Pick light and dark variants (`Themes.isDark()`); charts keep the colors they were created with.
- **Every new text goes to both message files** (English and Portuguese, same `%s` order); no user text in the
  code. Check with `python3 tools/i18n/check_messages.py`. Never decide by comparing a translated message (use a flag).
- **Numbers and dates** use the default locale (the app language): no hardcoded `new Locale("pt", "BR")`. CSV files
  follow the system locale (`Languages.systemLocale()`), as Excel does.
- **Red means "negative" to the owner:** increases are blue, decreases green (Comparar). Bars that show a size
  ("A × B") use colors that mean neither: A gray, B orange.
- **Executions from samples:** the app samples every ~1 s, so executions shorter than that are undercounted and look
  like ~1 s each (seen: 242 "1 s" executions for 1,440,000 real ones of 0.125 ms). Show "≥ N" / "< 1 s" and no Cause
  when most executions are seen in a single sample (`PeriodComparison.Executions.isShort`).
- **`.gitignore` hides `store/entity/database`:** the rule `database` (the owner's history folder) also matches that
  source package, so a new entity there is left out by `git add -A`: add it with `git add -f` and check `git status`.
- Do not use the owner's real data (`configuration/`, `database/`, `filters.yaml` of their install) in commits,
  and work on copies of it in tests.

## Headless checks

Get app objects without opening the window:

```java
Object comp = config.dagger.DaggerMainComponent.create();
// private javax.inject.Provider fields: configurationManagerProvider, storeManagerProvider, ashFilterProvider,
// filteredAshLoaderProvider, colorManagerProvider  (getDeclaredField + setAccessible + get())
cm.loadCurrentConfiguration(conn); sm.setUpBDBAndDAO(conn); org.rtv.Options.getInstance();
```

Run from a scratch directory holding copies of `configuration/<conn>` and `database/<conn>`:
`java -Djava.awt.headless=true -Djava.util.prefs.userRoot=<scratch>/prefs -cp app.jar:bc-fips-1.0.2.4.jar:<test classes> Test`.
Panels can be rendered to PNG (set size, lay out recursively, `printAll`) to review layout in both themes.
Call `gui.util.Languages.apply("en"|"pt")` and `Themes.apply(...)` before creating components to check both
languages and themes. Components that load only when `isShowing()` stay empty headless, and dialogs (`JDialog`,
`JOptionPane`) cannot be shown without a display: render their content panel, or leave them to the owner.
A SwingX RolloverProducer exception is noise.

## Test database and test load

A local Oracle 19c EE runs in Docker (container `oracle19c`, PDB `orclpdb1` on localhost:1521, test user
`user_teste`). The app has a connection for it, **"LOCAL - Oracle 19c TESTE"** (profile OracleSE), so the owner
can collect from it while a test load runs, and the history lands in `database/LOCAL - Oracle 19c TESTE`.

`tools/testdb/testdb.sh` creates known activity there (password from `ASHV_TESTDB_PASSWORD` or
`~/.config/mp-ashv/testdb.env`, never in the repo):

```bash
tools/testdb/testdb.sh start                     # start the container, fix a lost network, wait for the PDB
tools/testdb/testdb.sh setup                     # test tables (once): ashv_t 1M rows, invisible index, lock row
tools/testdb/testdb.sh run <scenario> [min] [sessions]   # background load; prints the start time (DB clock)
tools/testdb/testdb.sh status | stop | cleanup
```

Scenarios: `cpu`, `io` (direct path reads), `plan_change` (same SQL_ID, new plan at half time: index made visible),
`long_exec` (executions of several seconds), `many_execs` (short PK lookups), `lock` (row lock holder + waiters),
`mixed`, `plsql` (package `ashv_pkg` with 3 procedures, each running its own SQL: `PLSQL_ENTRY`; `calc_total` runs its SQL
through the private function `sum_sqrt`: PL/SQL source differs from the entry). Every session sets MODULE `ashv_test` and ACTION = scenario, so the app can filter them.
The script refuses to connect unless port 1521 is published by the container: production databases are reached
through SSM tunnels on localhost ports.

## Package to share

`tools/dist/make-dist.sh` builds `ashv/target/dist/MP-ASH-Viewer-v<version>.zip` (version from `AppLogo.VERSION`):
`mp_ash_viewer_v<version>.jar`, `bc-fips-1.0.2.4.jar`, `exec_ashv.sh` / `exec_ashv.bat` (from `tools/dist/files`,
`@VERSION@` replaced: run in their folder, no absolute paths, `ASHV_XMX` default 256m, check bc-fips, reset
connections left as "running: true" by an abrupt exit), installation `README.txt`, grants script and LICENSE. No JDBC
driver (Oracle license): `lib/` is for the user's driver.

Every new version gets a GitHub release with that zip: bump `AppLogo.VERSION`, add the version to `CHANGELOG.md`, write `tools/dist/notes/v<version>.md`,
commit, tag `v<version>` and push it to `pessoal`, then `tools/dist/make-dist.sh --release`. The repo is public
(since 2026-10-29): anyone can download the release, so never commit client data (names, hosts, paths).

## Commits

Commit only when asked. Messages: `feature: ...` / `fix: ...` with a short body in English. Remotes: `origin` is
upstream (no push access), `pessoal` is the fork on GitHub.
