package gui.gantt;

import com.egantt.model.drawing.ContextResources;
import com.egantt.model.drawing.DrawingState;
import com.egantt.swing.component.ComponentResources;
import com.egantt.swing.component.context.BasicComponentContext;
import com.egantt.swing.component.tooltip.ToolTipState;
import com.egantt.swing.table.list.BasicJTableList;
import core.filter.AshFilter;
import core.filter.FilteredAshLoader;
import core.manager.ColorManager;
import core.manager.ConstantManager;
import core.processing.GetFromRemoteAndStore;
import ext.egantt.drawing.painter.context.BasicPainterContext;
import ext.egantt.swing.GanttTable;
import gui.BasicFrame;
import gui.detail.SessionDetail;
import gui.detail.SqlDetail;
import gui.filter.FilterPopup;
import config.Labels;
import core.compare.PeriodComparison;
import gui.util.CsvExport;
import gui.util.SqlTextTooltip;
import gui.util.ProgressBarUtil;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.jdesktop.swingx.JXTable;
import org.jfree.chart.util.GanttParam;
import org.jfree.chart.util.IDetailPanel;
import profile.IProfile;
import store.StoreManager;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

@Slf4j
public class MonitorGantt2 extends JPanel implements IDetailPanel {
    private BasicFrame jFrame;
    private StoreManager storeManager;
    private GetFromRemoteAndStore getFromRemoteAndStore;
    private ColorManager colorManager;

    private JPanel main;

    private JSplitPane splitPaneSqlSession;

    private GanttDataById2 ganttDataByIdSqlId;
    private GanttDataById2 ganttDataByIdSessionId;

    private String[][] columnNamesSqls = {{"Activity %", "SQL ID", "SQL type"}};

    /** Executions are counted from the raw samples: only for selections up to this length */
    private static final long EXEC_STATS_MAX_RANGE = 6 * 3600_000L;
    /** Executions per SQL_ID of the selection; null when SQL_EXEC_ID is not collected (columns hidden) */
    private volatile Map<String, PeriodComparison.ExecutionStats> execStats;
    private volatile boolean execStatsTooLong;
    /** Real executions of the selection (readings of v$sqlstats), null when fewer than two readings fall in it */
    private volatile core.sqlstats.SqlStats.Period realStats;
    private String[][] columnNamesSessions = {{"Activity %", "Session ID", "Session Serial#", "Username", "Program"}};

    @Getter @Setter private String waitClassG = "";

    @Getter @Setter private IProfile iProfile;

    @Getter @Setter private GanttParam ganttParam;

    @Getter @Setter private boolean isHistory;

    @Getter private AshFilter ashFilter;
    private FilteredAshLoader filteredAshLoader;
    private GanttParam lastGanttParamIn;

    public MonitorGantt2(BasicFrame jFrame, StoreManager storeManager,
                         GetFromRemoteAndStore getFromRemoteAndStore, ColorManager colorManager) {
        this.jFrame = jFrame;
        this.storeManager = storeManager;
        this.getFromRemoteAndStore = getFromRemoteAndStore;
        this.colorManager = colorManager;
        this.init();
    }

    /**
     * Enable filters: data from raw data when a filter is active, reload on filter change
     */
    public void setAshFilter(AshFilter ashFilter) {
        setAshFilter(ashFilter, true);
    }

    /**
     * @param reloadOnChange false for short-lived panels reloaded by their owner
     */
    public void setAshFilter(AshFilter ashFilter, boolean reloadOnChange) {
        this.ashFilter = ashFilter;
        this.filteredAshLoader = new FilteredAshLoader(storeManager, ashFilter);
        if (reloadOnChange) this.ashFilter.addListener(() -> {
            if (lastGanttParamIn != null) {
                SwingUtilities.invokeLater(() -> LoadDataToDetail(lastGanttParamIn));
            }
        });
    }

    @Override
    public void LoadDataToDetail(GanttParam ganttParamIn) {
        this.lastGanttParamIn = ganttParamIn;
        ProgressBarUtil.loadProgressBar(this, this.main, "Loading, please wait...");
        Thread t = new Thread() {
            @Override
            public void run() {
                try {
                    setTimeRange();
                    initGui();
                    loadDataToJPanelsPrivate0(ganttParamIn);
                } catch (Exception e){
                    e.printStackTrace();
                }
            }
        };
        t.start();
    }

    public void clearGui(){
        this.main.removeAll();
    }

    private void init() {
        this.setLayout(new GridLayout(1, 1, 3, 3));
        this.main = new JPanel();
        this.main.setLayout(new GridLayout(1, 1, 3, 3));

        this.splitPaneSqlSession = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT);

        this.add(this.main);
    }

    private void initGui() {
        this.ganttDataByIdSqlId = new GanttDataById2(storeManager, (byte) 0); // Sql Id
        this.ganttDataByIdSessionId = new GanttDataById2(storeManager, (byte) 1); // Session Id

        this.ganttDataByIdSqlId.setIProfile(getIProfile());
        this.ganttDataByIdSessionId.setIProfile(getIProfile());
    }

    private void clearListOfGanttDataById() {
        this.ganttDataByIdSqlId.clear();
        this.ganttDataByIdSessionId.clear();
    }

    private void loadDataToJPanelsPrivate0(GanttParam ganttParamIn) {
        GanttParam ganttParamTo = new GanttParam.Builder(
                ganttParamIn.getBeginTime(), ganttParamIn.getEndTime())
                .sqlId(ganttParamIn.getSqlId())
                .sessionId(ganttParamIn.getSessionId())
                .serial(ganttParamIn.getSerial())
                .currentFileR(ganttParamIn.getCurrentFileR())
                .tsName(ganttParamIn.getTsName())
                .waitClass(waitClassG.isEmpty() ? ganttParamIn.getWaitClass() : waitClassG)
                .dbaFilesIdList(ganttParamIn.getDbaFilesIdList())
                .build();

        this.clearListOfGanttDataById();

        if (ashFilter != null && ashFilter.isActive()) {
            AshFilter.Matcher filterMatcher = ashFilter.matcher(
                    storeManager.getConfigurationManager().getCurrentConfiguration().getSqlColProfileList());
            this.ganttDataByIdSqlId.computeGanttDataFromRaw(ganttParamTo, filteredAshLoader, filterMatcher); // Sql Id data
            this.ganttDataByIdSessionId.computeGanttDataFromRaw(ganttParamTo, filteredAshLoader, filterMatcher); // Session Id
        } else {
            this.ganttDataByIdSqlId.computeGanttDataFromBDB(ganttParamTo); // Sql Id data
            this.ganttDataByIdSessionId.computeGanttDataFromBDB(ganttParamTo); // Session Id
        }

        loadExecStats(ganttParamTo);
        this.addGanttTablesToJPanel();
    }

    /** Executions and time per execution of the selection, with the rule of the comparison (short ones: a minimum) */
    private void loadExecStats(GanttParam ganttParam) {
        execStats = null;
        execStatsTooLong = false;
        realStats = iProfile != null && IProfile.isOracle(iProfile.getProfileName())
                ? core.sqlstats.SqlStats.period(storeManager, (long) ganttParam.getBeginTime(), (long) ganttParam.getEndTime())
                : null;
        boolean collected = iProfile != null && storeManager.getConfigurationManager().getCurrentConfiguration()
                .getSqlColProfileList().stream().anyMatch(c -> c.getColName().equalsIgnoreCase("SQL_EXEC_ID"));
        if (!collected || ashFilter == null) {
            return;
        }
        long begin = (long) ganttParam.getBeginTime();
        long end = (long) ganttParam.getEndTime();
        if (end - begin > EXEC_STATS_MAX_RANGE) {
            execStatsTooLong = true;
            execStats = Collections.emptyMap();
            return;
        }
        try {
            execStats = PeriodComparison.executionsBySqlId(storeManager, iProfile, ashFilter.matcher(
                    storeManager.getConfigurationManager().getCurrentConfiguration().getSqlColProfileList()), begin, end);
        } catch (Exception e) {
            log.error("Executions of the selection", e);
            execStats = null;
        }
    }

    /** A cell of the executions columns: text as shown, sorted by its number */
    private static final class ExecCell implements Comparable<ExecCell> {
        private final double sortKey;
        private final String text;

        ExecCell(double sortKey, String text) {
            this.sortKey = sortKey;
            this.text = text;
        }

        @Override
        public int compareTo(ExecCell o) {
            return Double.compare(sortKey, o.sortKey);
        }

        @Override
        public String toString() {
            return text;
        }
    }

    /** Real executions of a SQL_ID: "≥" when part of the period is unknown */
    private static ExecCell realExecs(core.sqlstats.SqlStats.Stat st, java.text.DecimalFormat count) {
        if (st == null || st.isUnknown()) {
            return new ExecCell(-1, "—");
        }
        return new ExecCell(st.getExecutions(), (st.isComplete() ? "" : "≥ ") + count.format(st.getExecutions()));
    }

    private static ExecCell realTime(core.sqlstats.SqlStats.Stat st) {
        if (st != null && st.isRunning()) { // sorted with the slowest: it has not ended
            return new ExecCell(st.getElapsedUs() / 1e6, Labels.getLabel("gui.real.running"));
        }
        double t = st == null || st.isUnknown() ? Double.NaN : st.secondsPerExecution();
        return new ExecCell(Double.isNaN(t) ? -1 : t, gui.compare.ComparePanel.preciseTime(t));
    }

    /**
     * The 3 columns of the SQL table plus, when known, the real Execs and Time/exec (v$sqlstats) and the estimated
     * ones (samples)
     */
    private Object[][] withExecutions(Object[][] data, core.sqlstats.SqlStats.Period real,
                                      Map<String, PeriodComparison.ExecutionStats> stats) {
        java.text.DecimalFormat count = new java.text.DecimalFormat("#,##0");
        int width = 3 + (real != null ? 2 : 0) + (stats != null ? 2 : 0);
        Object[][] out = new Object[data.length][];
        for (int r = 0; r < data.length; r++) {
            out[r] = Arrays.copyOf(data[r], width);
            String sqlId = String.valueOf(data[r][1]);
            int c = 3;
            if (real != null) {
                core.sqlstats.SqlStats.Stat st = real.get(sqlId);
                out[r][c++] = realExecs(st, count);
                out[r][c++] = realTime(st);
            }
            if (stats == null) {
                continue;
            }
            PeriodComparison.ExecutionStats e = stats.get(sqlId);
            if (e == null) {
                out[r][c++] = new ExecCell(-1, "—");
                out[r][c] = new ExecCell(-1, "—");
            } else if (e.isShort()) {
                out[r][c++] = new ExecCell(e.getCount(), "≥ " + count.format(e.getCount()));
                out[r][c] = new ExecCell(0.5, Labels.getLabel("gui.compare.short"));
            } else {
                out[r][c++] = new ExecCell(e.getCount(), count.format(e.getCount()));
                out[r][c] = new ExecCell(e.getSecondsPerExecution(), gui.compare.ComparePanel.time(e.getSecondsPerExecution()));
            }
        }
        return out;
    }

    /** Readings used for the real values, e.g. "09:00 – 09:20" */
    private static String readings(core.sqlstats.SqlStats.Period real) {
        return gui.util.Ui.period(real.getFrom(), real.getTo());
    }

    /** Narrow column for a number: as wide as its header */
    private static void narrow(JXTable table, int col) {
        java.awt.FontMetrics fm = table.getTableHeader().getFontMetrics(table.getTableHeader().getFont());
        int w = Math.max(64, fm.stringWidth(String.valueOf(table.getColumnModel().getColumn(col).getHeaderValue())) + 24);
        table.getColumnExt(col).setPreferredWidth(w);
        table.getColumnExt(col).setMaxWidth(w + 30);
    }

    /**
     * PL/SQL origin of the SQL_ID of each row (kept with the SQL texts), null when no row has one
     *
     * @param sqlIdIndex index of the SQL_ID in the rows
     */
    private static String[] sources(java.util.List<Object[]> rows, int sqlIdIndex) {
        core.sqltext.SqlTexts texts = core.sqltext.SqlTexts.get();
        if (texts == null) {
            return null;
        }
        String[] out = new String[rows.size()];
        boolean any = false;
        for (int r = 0; r < out.length; r++) {
            Object sqlId = rows.get(r)[sqlIdIndex];
            out[r] = sqlId == null ? null : texts.source(String.valueOf(sqlId));
            any |= out[r] != null;
        }
        return any ? out : null;
    }

    private static String[] sources(Object[][] rows, int sqlIdIndex) {
        return sources(Arrays.asList(rows), sqlIdIndex);
    }

    private GanttTable getGanttDataToViewSqlId() {
        final GanttTable tableGanttSql;
        Map<String, PeriodComparison.ExecutionStats> stats = execStats;
        core.sqlstats.SqlStats.Period real = realStats;
        boolean withExecs = stats != null;
        List<String> header = new ArrayList<>(Arrays.asList(columnNamesSqls[0]));
        int realCol = -1;
        if (real != null) {
            realCol = header.size();
            header.add(Labels.getLabel("gui.gantt.rexecs"));
            header.add(Labels.getLabel("gui.gantt.rtpe"));
        }
        int estCol = -1;
        if (withExecs) {
            estCol = header.size();
            header.add(Labels.getLabel("gui.gantt.execs"));
            header.add(Labels.getLabel("gui.gantt.tpe"));
        }
        String[][] names = {header.toArray(new String[0])};
        Object[][] rows = ganttDataByIdSqlId.getDataToGantt(3);
        if (withExecs || real != null) {
            rows = withExecutions(rows, real, stats);
        }
        // where each SQL is written in PL/SQL: a column only when some SQL has it
        String[] sources = sources(rows, 1);
        int sourceCol = -1;
        if (sources != null) {
            sourceCol = names[0].length;
            String[] withSource = Arrays.copyOf(names[0], sourceCol + 1);
            withSource[sourceCol] = Labels.getLabel("gui.plsqlsource.column");
            names = new String[][]{withSource};
            for (int r = 0; r < rows.length; r++) {
                rows[r] = Arrays.copyOf(rows[r], sourceCol + 1);
                rows[r][sourceCol] = sources[r] == null ? "" : sources[r];
            }
        }
        tableGanttSql = new GanttTable(
                rows,
                names,
                getBasicJTableList(),
                ganttDataByIdSqlId.getListClassAndEvents());
        tableGanttSql.setRowHeightForJtable(23);
        tableGanttSql.getJXTable().setColumnControlVisible(true);

        tableGanttSql.getJXTable().getColumnExt(0).setEditable(false);
        tableGanttSql.getJXTable().getColumnExt(1).setEditable(false);
        tableGanttSql.getJXTable().getColumnExt(2).setEditable(false);
        javax.swing.table.DefaultTableCellRenderer right = new javax.swing.table.DefaultTableCellRenderer();
        right.setHorizontalAlignment(SwingConstants.RIGHT);
        int numbers = 3 + (real != null ? 2 : 0) + (withExecs ? 2 : 0); // the number columns end here
        for (int c = 3; c < numbers; c++) {
            JXTable t = tableGanttSql.getJXTable();
            String tip;
            if (c == realCol) {
                tip = String.format(Labels.getLabel("gui.gantt.rexecs.tooltip"), readings(real));
            } else if (c == realCol + 1 && realCol >= 0) {
                tip = String.format(Labels.getLabel("gui.gantt.rtpe.tooltip"), readings(real));
            } else {
                tip = Labels.getLabel(execStatsTooLong ? "gui.gantt.execs.toolong" : "gui.gantt.execs.tooltip");
            }
            t.getColumnExt(c).setEditable(false);
            t.getColumnExt(c).setToolTipText(gui.util.Ui.wrapTip(tip));
            ((javax.swing.table.TableRowSorter<?>) t.getRowSorter()).setComparator(c, Comparator.naturalOrder());
            t.getColumnExt(c).setCellRenderer(right);
            narrow(t, c);
        }

        if (sourceCol >= 0) {
            tableGanttSql.getJXTable().getColumnExt(sourceCol).setEditable(false);
            tableGanttSql.getJXTable().getColumnExt(sourceCol).setToolTipText(gui.util.Ui.wrapTip(Labels.getLabel("gui.plsqlsource.tooltip")));
            tableGanttSql.getJXTable().getColumnExt(sourceCol).setPreferredWidth(260); // OWNER.PACKAGE.PROCEDURE
        }

        tableGanttSql.getJXTable().setCellSelectionEnabled(true);

        setDoubleClickForColSqlId(tableGanttSql.getJXTable(), 1); // Open SQL id detail for double click event

        JXTable sqlTable = tableGanttSql.getJXTable();
        SqlTextTooltip.install(sqlTable, (row, col) -> sqlTable.convertColumnIndexToModel(col) == 1
                ? String.valueOf(sqlTable.getModel().getValueAt(sqlTable.convertRowIndexToModel(row), 1)) : null);

        if (ashFilter != null) {
            JXTable t = tableGanttSql.getJXTable();
            FilterPopup.install(t, ashFilter, (row, col) -> Collections.singletonList(Collections.singletonList(
                    FilterPopup.condition(iProfile.getSqlIdColName(),
                            String.valueOf(t.getModel().getValueAt(t.convertRowIndexToModel(row), 1))))));
        }

        setTooltipAndPercent(tableGanttSql);

        return tableGanttSql;
    }

    private GanttTable getGanttDataToViewSession() {
        final GanttTable tableGanttSessions;
        tableGanttSessions = new GanttTable(
                ganttDataByIdSessionId.getDataToGantt(5),
                columnNamesSessions,
                getBasicJTableList(),
                ganttDataByIdSessionId.getListClassAndEvents());

        tableGanttSessions.setRowHeightForJtable(23);
        tableGanttSessions.getJXTable().setColumnControlVisible(true);
        tableGanttSessions.getJXTable().getColumnExt(2).setVisible(false); //Set invisible for session Serial

        tableGanttSessions.getJXTable().getColumnExt(0).setEditable(false);
        tableGanttSessions.getJXTable().getColumnExt(1).setEditable(false);
        tableGanttSessions.getJXTable().getColumnExt(2).setEditable(false);
        tableGanttSessions.getJXTable().getColumnExt(3).setEditable(false);

        tableGanttSessions.getJXTable().setCellSelectionEnabled(true);

        setDoubleClickForColSessionId(tableGanttSessions.getJXTable(), 1, 2);

        if (ashFilter != null) {
            JXTable t = tableGanttSessions.getJXTable();
            FilterPopup.install(t, ashFilter, (row, col) -> {
                int modelRow = t.convertRowIndexToModel(row);
                List<List<Map.Entry<String, String>>> entries = new ArrayList<>();
                entries.add(Arrays.asList(
                        FilterPopup.condition(iProfile.getSessColName(), String.valueOf(t.getModel().getValueAt(modelRow, 1))),
                        FilterPopup.condition(iProfile.getSerialColName(), String.valueOf(t.getModel().getValueAt(modelRow, 2)))));

                Object program = t.getModel().getValueAt(modelRow, 4);
                boolean hasProgramCol = storeManager.getConfigurationManager().getCurrentConfiguration()
                        .getSqlColProfileList().stream().anyMatch(c -> c.getColName().equalsIgnoreCase("PROGRAM"));
                if (hasProgramCol && program != null && !String.valueOf(program).isEmpty()) {
                    entries.add(Collections.singletonList(FilterPopup.condition("PROGRAM", String.valueOf(program))));
                }
                return entries;
            });
        }

        setTooltipAndPercent(tableGanttSessions);

        return tableGanttSessions;
    }

    private void addGanttTablesToJPanel() {
        // Sql
        JScrollPane leftPaneSql = new JScrollPane(ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED);
        leftPaneSql.getViewport().setScrollMode(JViewport.SIMPLE_SCROLL_MODE);
        leftPaneSql.setViewportView(this.getGanttDataToViewSqlId().getJXTable());
        leftPaneSql.setVerticalScrollBar(leftPaneSql.getVerticalScrollBar());

        // Session
        JScrollPane rightPaneSession = new JScrollPane(ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED);
        rightPaneSession.getViewport().setScrollMode(JViewport.SIMPLE_SCROLL_MODE);
        rightPaneSession.setViewportView(this.getGanttDataToViewSession().getJXTable());
        rightPaneSession.setVerticalScrollBar(rightPaneSession.getVerticalScrollBar());

        splitPaneSqlSession.setLeftComponent(titled(Labels.getLabel("gui.gantt.sql"), leftPaneSql));
        splitPaneSqlSession.setRightComponent(titled(Labels.getLabel("gui.gantt.sessions"), rightPaneSession));
        splitPaneSqlSession.setDividerLocation(this.getWidth() / 2);
        splitPaneSqlSession.setOneTouchExpandable(true);

        splitPaneSqlSession.requestFocus();

        JPanel tables = new JPanel(new BorderLayout());
        tables.add(createExportBar(), BorderLayout.NORTH);
        tables.add(this.splitPaneSqlSession, BorderLayout.CENTER);

        this.main.removeAll();
        this.main.add(tables);
        this.repaint();
        this.validate();
    }

    /** Table under a blue title */
    private static JPanel titled(String title, JComponent table) {
        JPanel head = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        head.add(gui.util.Ui.title(title));
        JPanel panel = new JPanel(new BorderLayout());
        panel.add(head, BorderLayout.NORTH);
        panel.add(table, BorderLayout.CENTER);
        return panel;
    }

    /** "Exportar CSV" menu: Top SQL or Top sessions, with the samples of each wait class */
    private JPanel createExportBar() {
        JButton export = new JButton(Labels.getLabel("gui.export.button") + " \u25BE");
        export.setToolTipText(Labels.getLabel("gui.export.tooltip"));

        JPopupMenu menu = new JPopupMenu();
        JMenuItem sql = new JMenuItem(Labels.getLabel("gui.export.topsql"));
        sql.addActionListener(e -> export(ganttDataByIdSqlId, columnNamesSqls[0], "TopSQL"));
        JMenuItem sessions = new JMenuItem(Labels.getLabel("gui.export.topsessions"));
        sessions.addActionListener(e -> export(ganttDataByIdSessionId, columnNamesSessions[0], "TopSessoes"));
        menu.add(sql);
        menu.add(sessions);
        export.addActionListener(e -> menu.show(export, 0, export.getHeight()));

        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        bar.add(export);
        // the period the tables cover, as the Locks sub tab shows it
        if (lastGanttParamIn != null) {
            JLabel period = new JLabel(String.format(Labels.getLabel("gui.gantt.period"), gui.util.Ui.period(
                    (long) lastGanttParamIn.getBeginTime(), (long) lastGanttParamIn.getEndTime())));
            period.setForeground(gui.util.Ui.accent(period));
            bar.add(Box.createHorizontalStrut(12));
            bar.add(period);
        }
        return bar;
    }

    private void export(GanttDataById2 data, String[] columnNames, String tab) {
        if (data == null || lastGanttParamIn == null) {
            return;
        }
        List<String> groups = new ArrayList<>();
        List<Object[]> rows = data.getDataToExport(columnNames.length, groups);

        List<String> header = new ArrayList<>();
        header.add(Labels.getLabel("gui.export.col.activity"));
        header.add(Labels.getLabel("gui.export.col.samples"));
        header.addAll(Arrays.asList(columnNames).subList(1, columnNames.length));
        header.addAll(groups);
        if (data == ganttDataByIdSqlId) {
            withExecutionsCsv(header, rows);
        }
        String[] sources = data == ganttDataByIdSqlId ? sources(rows, 2) : null;
        if (sources != null) { // where each SQL is written in PL/SQL, last column
            header.add(Labels.getLabel("gui.plsqlsource.column"));
            for (int r = 0; r < rows.size(); r++) {
                Object[] row = Arrays.copyOf(rows.get(r), rows.get(r).length + 1);
                row[row.length - 1] = sources[r] == null ? "" : sources[r];
                rows.set(r, row);
            }
        }

        CsvExport.save(this, CsvExport.fileName(
                storeManager.getConfigurationManager().getCurrentConfiguration().getConfigName(), tab,
                (long) lastGanttParamIn.getBeginTime(), (long) lastGanttParamIn.getEndTime()), header, rows);
    }

    /**
     * CSV of Top SQL: real executions and seconds per execution (v$sqlstats), then the estimated ones (samples);
     * a minimum ("≥" in the table) has its own column
     */
    private void withExecutionsCsv(List<String> header, List<Object[]> rows) {
        core.sqlstats.SqlStats.Period real = realStats;
        Map<String, PeriodComparison.ExecutionStats> stats = execStats;
        if (real == null && stats == null) {
            return;
        }
        if (real != null) {
            header.add(Labels.getLabel("gui.gantt.rexecs"));
            header.add(Labels.getLabel("gui.gantt.rtpe") + " (s)");
            header.add(Labels.getLabel("gui.gantt.rexecs") + " " + Labels.getLabel("gui.gantt.minimum"));
        }
        if (stats != null) {
            header.add(Labels.getLabel("gui.gantt.execs"));
            header.add(Labels.getLabel("gui.gantt.tpe") + " (s)");
            header.add(Labels.getLabel("gui.gantt.execs") + " " + Labels.getLabel("gui.gantt.minimum"));
        }
        for (int r = 0; r < rows.size(); r++) {
            Object[] row = rows.get(r);
            String sqlId = String.valueOf(row[2]);
            List<Object> values = new ArrayList<>(Arrays.asList(row));
            if (real != null) {
                core.sqlstats.SqlStats.Stat st = real.get(sqlId);
                boolean known = st != null && !st.isUnknown();
                values.add(known ? st.getExecutions() : null);
                values.add(known && !Double.isNaN(st.secondsPerExecution()) ? st.secondsPerExecution() : null);
                values.add(known ? Labels.getLabel(st.isComplete() ? "gui.gantt.no" : "gui.gantt.yes") : null);
            }
            if (stats != null) {
                PeriodComparison.ExecutionStats e = stats.get(sqlId);
                values.add(e == null ? null : e.getCount());
                values.add(e == null || e.isShort() ? null : e.getSecondsPerExecution());
                values.add(e == null ? null : Labels.getLabel(e.isShort() ? "gui.gantt.yes" : "gui.gantt.no"));
            }
            rows.set(r, values.toArray());
        }
    }

    private void setTooltipAndPercent(GanttTable gantttable) {
        final String textPainter = ConstantManager.TEXT_PAINTER;
        BasicPainterContext graphics = new BasicPainterContext();
        graphics.setPaint(getTextColor()); // theme text color (readable in dark mode)
        graphics.put(textPainter, new Font(null, Font.BOLD, 10));
        gantttable.getDrawingContext().put(textPainter,
                ContextResources.GRAPHICS_CONTEXT, graphics);
    }

    private BasicJTableList getBasicJTableList() {
        BasicJTableList tableListSqls = new BasicJTableList();
        {
            BasicComponentContext componentContext = new BasicComponentContext();
            ToolTipState state = (event, cellState) -> {
                DrawingState drawing = cellState.getDrawing();
                Object key = drawing != null ? drawing.getValueAt(event.getPoint()) : null;
                if (key == null)
                    return "";
                return key.toString();
            };
            componentContext.put(ComponentResources.TOOLTIP_STATE, state);
            tableListSqls.setRendererComponentContext(componentContext);
        }
        return tableListSqls;
    }


    public void setDoubleClickForColSqlId(JXTable table, int columnIndex){
        table.addMouseListener(new MouseAdapter(){
            public void mouseClicked(MouseEvent e)
            {
                if (e.getClickCount() == 2)
                {
                    final Object valueAt = table.getModel().getValueAt(table.getSelectedRow(), columnIndex);
                    new SqlDetail(jFrame, new GanttParam.Builder(ganttParam.getBeginTime(), ganttParam.getEndTime()).build(),
                            (String) valueAt, storeManager, getFromRemoteAndStore, colorManager);
                }
            }
        });
    }

    public void setDoubleClickForColSessionId(JXTable table, int cIndexSess, int cIndexSerial){
        table.addMouseListener(new MouseAdapter(){
            public void mouseClicked(MouseEvent e)
            {
                if (e.getClickCount() == 2)
                {
                    final Object valueAtSessId = table.getModel().getValueAt(table.getSelectedRow(), cIndexSess);
                    final Object valueAtSerial = table.getModel().getValueAt(table.getSelectedRow(), cIndexSerial);

                    new SessionDetail(jFrame,
                            new GanttParam.Builder(ganttParam.getBeginTime(), ganttParam.getEndTime())
                                    .sessionId((String) valueAtSessId).serial((String) valueAtSerial).build(),
                            storeManager, getFromRemoteAndStore, colorManager);
                }
            }
        });
    }

    private void setTimeRange(){
        if (!isHistory){
            double start = getFromRemoteAndStore.getCurrServerTime() - ConstantManager.CURRENT_WINDOW;
            double end = getFromRemoteAndStore.getCurrServerTime();

            ganttParam = new GanttParam.Builder(start, end).build();
        }
    }

    private static Color getTextColor() {
        Color color = UIManager.getColor("Table.foreground");
        return color != null ? color : Color.BLACK;
    }
}
