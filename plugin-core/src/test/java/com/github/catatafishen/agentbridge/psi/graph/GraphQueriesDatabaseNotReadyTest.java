package com.github.catatafishen.agentbridge.psi.graph;

import com.github.catatafishen.agentbridge.session.db.ConversationDatabase;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Knowledge Graph tool window can be restored before the startup activity has opened
 * {@link ConversationDatabase}. The read-side graph queries must then report "nothing yet"
 * instead of throwing, which used to fail the whole tool window with a NullPointerException.
 * Pure JDBC against in-memory SQLite: no IntelliJ platform needed.
 */
class GraphQueriesDatabaseNotReadyTest {

    private final ConversationDatabase notReady = new ConversationDatabase();

    @Test
    void statsAreEmptyWhileDatabaseIsNotInitialised() {
        CodeGraphStore.GraphStats stats = GraphDashboardQueries.getStats(notReady);

        assertTrue(stats.isEmpty());
        assertEquals(new CodeGraphStore.GraphStats(0, 0, 0, 0, 0, 0, 0), stats);
    }

    @Test
    void listQueriesAreEmptyWhileDatabaseIsNotInitialised() {
        assertEquals(List.of(), GraphDashboardQueries.getHotspots(notReady, 7));
        assertEquals(List.of(), GraphDashboardQueries.getExplorerRows(notReady, 100));
        assertEquals(List.of(), GraphDashboardQueries.getRecentActivity(notReady, 10));
    }

    @Test
    void fileDetailKeepsThePathWhileDatabaseIsNotInitialised() {
        CodeGraphStore.FileDetail detail = GraphDashboardQueries.getFileDetail(notReady, "src/Foo.java");

        assertEquals(new CodeGraphStore.FileDetail("src/Foo.java", List.of(), List.of(), List.of()), detail);
    }

    @Test
    void graphDataIsEmptyWhileDatabaseIsNotInitialised() {
        CodeGraphStore.GraphData data = GraphVisualizationLoader.load(notReady, 10, 10, 1);

        assertEquals(new CodeGraphStore.GraphData(List.of(), List.of()), data);
    }

    @Test
    void rawQueryFailsWithAnActionableErrorWhileDatabaseIsNotInitialised() {
        SQLException e = assertThrows(SQLException.class,
            () -> GraphRawQuery.queryRaw(notReady, "SELECT 1"));

        assertEquals(GraphRawQuery.DB_NOT_INITIALISED, e.getMessage());
    }

    @Test
    void queriesReadTheDatabaseOnceItIsInitialised() throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            ConversationDatabase db = new ConversationDatabase();
            db.initializeWithConnection(conn);
            try (Statement st = conn.createStatement()) {
                st.execute("INSERT INTO graph_file_index (path, content_hash, indexed_at, node_count, edge_count)"
                    + " VALUES ('src/Foo.java', 'h', 42, 3, 1)");
            }

            CodeGraphStore.GraphStats stats = GraphDashboardQueries.getStats(db);
            assertEquals(1, stats.fileCount());
            assertEquals(42, stats.lastIndexedAt());

            List<Map<String, Object>> rows = GraphRawQuery.queryRaw(db,
                "SELECT path FROM graph_file_index WHERE node_count = ?", 3);
            assertEquals(List.of(Map.of("path", "src/Foo.java")), rows);
        }
    }
}
