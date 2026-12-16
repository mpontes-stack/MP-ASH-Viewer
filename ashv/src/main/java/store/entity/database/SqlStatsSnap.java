package store.entity.database;

import com.sleepycat.persist.model.Entity;
import com.sleepycat.persist.model.PrimaryKey;

/**
 * One reading of the cumulative counters of v$sqlstats (summed per SQL_ID) for the SQL_IDs seen recently. The
 * difference between two readings gives the real executions and times of the interval (core.sqlstats.SqlStats).
 */
@Entity
public class SqlStatsSnap {
    /** Time of the reading, database clock (time of the last stored sample) */
    @PrimaryKey
    private long time;
    private String[] sqlIds;
    private long[] executions;
    /** Microseconds */
    private long[] elapsed;
    /** Microseconds */
    private long[] cpu;
    private long[] bufferGets;

    public SqlStatsSnap() {}

    public SqlStatsSnap(long time, String[] sqlIds, long[] executions, long[] elapsed, long[] cpu, long[] bufferGets) {
        this.time = time;
        this.sqlIds = sqlIds;
        this.executions = executions;
        this.elapsed = elapsed;
        this.cpu = cpu;
        this.bufferGets = bufferGets;
    }

    public long getTime() { return time; }
    public String[] getSqlIds() { return sqlIds; }
    public long[] getExecutions() { return executions; }
    public long[] getElapsed() { return elapsed; }
    public long[] getCpu() { return cpu; }
    public long[] getBufferGets() { return bufferGets; }
}
