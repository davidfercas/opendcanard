package io.opencanard.driver.jdbc;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.Properties;

/**
 * Test client for the OpenCanard JDBC driver.
 *
 * <pre>
 * OpenCanardJdbcClient &lt;url&gt; &lt;user&gt; &lt;password&gt; &lt;sql&gt;
 * </pre>
 *
 * Add -Dopencanard.jdbc.debug=true (or ?debug=true to the url) for debug output.
 */
public class OpenCanardJdbcClient {

    public static void main(String[] args) throws Exception {
        if (args.length != 4) {
            printUsage();
            System.exit(1);
        }

        String url = args[0];
        String user = args[1];
        String password = args[2];
        String sql = args[3];

        if (url.isEmpty() || user.isEmpty() || sql.isBlank()) {
            System.err.println("Error: url, user and sql must not be empty.");
            printUsage();
            System.exit(1);
        }

        Class.forName("io.opencanard.driver.jdbc.OpenCanardDriver");

        Properties props = new Properties();
        props.setProperty("user", user);
        props.setProperty("password", password);

        try (Connection conn = DriverManager.getConnection(url, props);
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {

            System.out.println("Connected to OpenCanard!\n");

            ResultSetMetaData meta = rs.getMetaData();
            int cols = meta.getColumnCount();

            for (int i = 1; i <= cols; i++) {
                System.out.print(meta.getColumnName(i) + "\t");
            }
            System.out.println();
            System.out.println("---------------------");

            while (rs.next()) {
                for (int i = 1; i <= cols; i++) {
                    System.out.print(rs.getObject(i) + "\t");
                }
                System.out.println();
            }
        }

        System.out.println();
        System.out.println("End");
    }

    private static void printUsage() {
        String cls = OpenCanardJdbcClient.class.getName();
        System.err.println("Usage: java -cp <driver jar> " + cls + " <url> <user> <password> <sql>");
        System.err.println();
        System.err.println("Example:");
        System.err.println("  java -cp <driver jar> " + cls
                + " jdbc:opencanard://localhost:8815 admin 'my-password' \"SELECT 42 AS answer\"");
    }
}