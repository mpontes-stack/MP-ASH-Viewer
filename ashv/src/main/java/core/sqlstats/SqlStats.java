package core.sqlstats;

import com.sleepycat.persist.EntityCursor;
import com.sleepycat.persist.EntityStore;
import com.sleepycat.persist.PrimaryIndex;
import core.snapshot.SnapshotService;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import store.StoreManager;
import store.entity.database.MainData;
import store.entity.database.SqlStatsSnap;

/**
 * Real executions and times of the SQL (Oracle): every 10 minutes (with the SQL text capture) the cumulative counters
 * of v$sqlstats of the SQL_IDs seen in the last 30 minutes are read and kept in the local history. The difference
 * between two readings is what the SQL really did in the interval, including the executions that no sample saw
 * (short executions, loops). A period gets the readings inside it: from the first to the last one.
 */
@Slf4j
public final class SqlStats {
    /** Time between two readings (the SQL text capture) */
    public static final long INTERVAL_MS = 10 * 60_000L;
    /** SQL_IDs seen in the samples of this window before the reading are read */
    public static final long TRACK_MS = 30 * 60_000L;
    /** Two readings further apart than this: the app did not read between them (closed, no connection) */
    static final long MAX_GAP_MS = 25 * 60_000L;
    /** A reading this close to the period still counts as inside it */
    static final long SLACK_MS = 60_000L;
    private static final Pattern ORACLE_SQL_ID = Pattern.compile("^[0-9a-z]{13}$");
    private static final int BATCH = 100;
    /** Summed per SQL_ID: children and plans; ids are checked against ORACLE_SQL_ID before */
    private static final String QUERY = "SELECT sql_id, SUM(executions), SUM(elapsed_time), SUM(cpu_time), "
            + "SUM(buffer_gets) FROM v$sqlstats WHERE sql_id IN (%s)%s GROUP BY sql_id";
    /** In the CDB root v$sqlstats also shows the SQL of the PDBs */
    private static final String CON_CDB = " AND con_id IN (0, TO_NUMBER(SYS_CONTEXT('USERENV', 'CON_ID')))";

    private final StoreManager storeManager;
    private final SnapshotService service;
    /** 11g: no con_id (retried without) */
    private volatile boolean cdbQuery = true;
    private long lastTime;

    public SqlStats(StoreManager storeManager, SnapshotService service) {
        this.storeManager = storeManager;
        this.service = service;
    }

    /** Readings of a store; null when the store has none and can not create them (read only) */
    public static PrimaryIndex<Long, SqlStatsSnap> index(EntityStore store) {
        try {
            return store.getPrimaryIndex(Long.class, SqlStatsSnap.class);
        } catch (Exception e) {
            return null;
        }
    }

    /** Time of the last stored sample (database clock), 0 when none */
    private long lastSampleTime() {
        try (EntityCursor<Long> keys = storeManager.getDatabaseDAO().getMainDataDAO().getPrimaryIndex().keys()) {
            Long last = keys.last();
            return last == null ? 0 : last;
        }
    }

    /**
     * Read v$sqlstats for the SQL_IDs and keep the reading (runs in the caller's thread)
     *
     * @param recent SQL_IDs of the samples of the last {@link #TRACK_MS}
     * @param time   time of the reading: the last stored sample (database clock)
     * @return SQL_IDs read, -1 when the database could not be read
     */
    public int capture(Collection<String> recent, long time) {
        if (time <= 0 || time == lastTime) {
            return 0; // no new samples (collection stopped): no new reading
        }
        List<String> ids = recent.stream().filter(id -> ORACLE_SQL_ID.matcher(id).matches()).collect(Collectors.toList());
        Map<String, long[]> values = new LinkedHashMap<>();
        for (int i = 0; i < ids.size(); i += BATCH) {
            SnapshotService.Result result = query(ids.subList(i, Math.min(ids.size(), i + BATCH)));
            if (!result.isOk()) {
                log.info("SQL stats capture: " + result.error);
                return -1; // a partial reading would look like SQL that stopped running
            }
            for (Object[] row : result.rows) {
                if (row[0] != null) {
                    values.put(String.valueOf(row[0]), new long[]{num(row[1]), num(row[2]), num(row[3]), num(row[4])});
                }
            }
        }
        int n = values.size();
        String[] sqlIds = new String[n];
        long[][] cols = new long[4][n];
        int k = 0;
        for (Map.Entry<String, long[]> e : values.entrySet()) {
            sqlIds[k] = e.getKey();
            for (int c = 0; c < 4; c++) {
                cols[c][k] = e.getValue()[c];
            }
            k++;
        }
        PrimaryIndex<Long, SqlStatsSnap> index = index(storeManager.getBerkleyDB().getStore());
        if (index == null) {
            return 0;
        }
        index.put(new SqlStatsSnap(time, sqlIds, cols[0], cols[1], cols[2], cols[3]));
        storeManager.getBerkleyDB().getStore().sync();
        lastTime = time;
        return n;
    }

    /** Time of the reading: the last stored sample */
    public long readingTime() {
        return lastSampleTime();
    }

    private SnapshotService.Result query(List<String> sqlIds) {
        String in = sqlIds.stream().map(id -> "'" + id + "'").collect(Collectors.joining(","));
        boolean cdb = cdbQuery;
        SnapshotService.Result result = service.run(
                Collections.singletonMap("sql", String.format(QUERY, in, cdb ? CON_CDB : "")),
                Collections.singletonMap("sql", "v$sqlstats")).get("sql");
        if (!result.isOk() && cdb && result.error != null
                && (result.error.contains("ORA-00904") || result.error.contains("ORA-02003"))) {
            cdbQuery = false;
            result = service.run(Collections.singletonMap("sql", String.format(QUERY, in, "")),
                    Collections.singletonMap("sql", "v$sqlstats")).get("sql");
        }
        return result;
    }

    private static long num(Object o) {
        return o instanceof Number ? ((Number) o).longValue() : 0;
    }

    /** Real values of the SQL of the history open in the app in [from, to]; null when not available */
    public static Period period(StoreManager storeManager, long from, long to) {
        try {
            PrimaryIndex<Long, SqlStatsSnap> index = index(storeManager.getBerkleyDB().getStore());
            return index == null ? null : period(index, from, to);
        } catch (Exception e) {
            log.info("SQL stats of the period: " + e.getMessage());
            return null;
        }
    }

    /**
     * Differences between the readings in [from, to] (a minute of slack at each end)
     *
     * @return null when fewer than two readings fall in the period
     */
    public static Period period(PrimaryIndex<Long, SqlStatsSnap> index, long from, long to) {
        List<SqlStatsSnap> snaps = new ArrayList<>();
        try (EntityCursor<SqlStatsSnap> cursor = index.entities(from - SLACK_MS, true, to + SLACK_MS, true)) {
            for (SqlStatsSnap s : cursor) {
                snaps.add(s);
            }
        }
        if (snaps.size() < 2) {
            return null;
        }
        Period out = new Period(snaps.get(0).getTime(), snaps.get(snaps.size() - 1).getTime());
        for (int i = 1; i < snaps.size(); i++) {
            SqlStatsSnap p = snaps.get(i - 1);
            SqlStatsSnap q = snaps.get(i);
            Map<String, Integer> before = positions(p);
            boolean gap = q.getTime() - p.getTime() > MAX_GAP_MS;
            out.gaps |= gap;
            for (int j = 0; j < q.getSqlIds().length; j++) {
                Stat stat = out.bySqlId.computeIfAbsent(q.getSqlIds()[j], id -> new Stat());
                Integer b = before.get(q.getSqlIds()[j]);
                if (b == null || gap) {
                    // not read before (first seen in this interval) or no reading in between: part of it is unknown
                    stat.complete = false;
                } else if (q.getExecutions()[j] < p.getExecutions()[b] || q.getElapsed()[j] < p.getElapsed()[b]) {
                    // the cursor left the shared pool and came back: what it did since then, a minimum
                    stat.complete = false;
                    stat.add(q.getExecutions()[j], q.getElapsed()[j], q.getCpu()[j], q.getBufferGets()[j]);
                } else {
                    stat.add(q.getExecutions()[j] - p.getExecutions()[b], q.getElapsed()[j] - p.getElapsed()[b],
                            q.getCpu()[j] - p.getCpu()[b], q.getBufferGets()[j] - p.getBufferGets()[b]);
                }
            }
        }
        if (out.gaps) {
            out.bySqlId.values().forEach(s -> s.complete = false);
        }
        return out;
    }

    private static Map<String, Integer> positions(SqlStatsSnap s) {
        Map<String, Integer> out = new HashMap<>(s.getSqlIds().length * 2);
        for (int i = 0; i < s.getSqlIds().length; i++) {
            out.put(s.getSqlIds()[i], i);
        }
        return out;
    }

    /** Real values per SQL_ID between the first and the last reading of a period */
    public static final class Period {
        private final long from;
        private final long to;
        private final Map<String, Stat> bySqlId = new HashMap<>();
        /** Some interval had no reading (app closed): every value is a minimum */
        private boolean gaps;

        Period(long from, long to) {
            this.from = from;
            this.to = to;
        }

        /** Time of the first reading */
        public long getFrom() { return from; }
        /** Time of the last reading */
        public long getTo() { return to; }

        /** null when the SQL_ID was not read in the period */
        public Stat get(String sqlId) {
            return bySqlId.get(sqlId);
        }
    }

    /** Real executions and times of one SQL_ID */
    public static final class Stat {
        private long executions;
        private long elapsedUs;
        private long cpuUs;
        private long bufferGets;
        /** false: some interval is unknown, the values are a minimum */
        private boolean complete = true;

        void add(long executions, long elapsedUs, long cpuUs, long bufferGets) {
            this.executions += executions;
            this.elapsedUs += elapsedUs;
            this.cpuUs += cpuUs;
            this.bufferGets += bufferGets;
        }

        public long getExecutions() { return executions; }
        public long getElapsedUs() { return elapsedUs; }
        public long getCpuUs() { return cpuUs; }
        public long getBufferGets() { return bufferGets; }
        public boolean isComplete() { return complete; }

        /** Elapsed seconds per execution, NaN without executions */
        public double secondsPerExecution() {
            return executions == 0 ? Double.NaN : elapsedUs / 1e6 / executions;
        }

        /**
         * Time used but no execution started in the period: a long execution that started before (v$sqlstats counts
         * an execution when it starts)
         */
        public boolean isRunning() {
            return executions == 0 && elapsedUs > 0 && !isUnknown();
        }

        /** Nothing known: incomplete and no execution counted */
        public boolean isUnknown() {
            return !complete && executions == 0;
        }
    }
}
