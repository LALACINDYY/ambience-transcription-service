import java.sql.*;

// Local maintenance helper. SQL is explicitly supplied by the operator, never by an HTTP user.
class Db {
  /**
   * Executes an operator-supplied SQL statement against the configured database.
   *
   * <p>Uses DB_URL, DB_USER and DB_PASSWORD resolved by db.sh from the shared configuration.
   * Prints result rows or the update count to standard output and closes JDBC resources on exit.
   * This utility performs no SQL validation and is intended only for explicit local maintenance.
   *
   * @param args command-line arguments; the first element must contain the complete SQL statement
   * @throws Exception if connection, execution or result retrieval fails
   * @throws ArrayIndexOutOfBoundsException if no SQL argument is supplied
   */
  public static void main(String[] args) throws Exception {
    try (var c =
            DriverManager.getConnection(
                System.getenv("DB_URL"),
                System.getenv("DB_USER"),
                System.getenv("DB_PASSWORD"));
        var s = c.createStatement()) {
      boolean rows = s.execute(args[0]);
      if (rows) {
        try (var r = s.getResultSet()) {
          while (r.next()) {
            for (int i = 1; i <= r.getMetaData().getColumnCount(); i++)
              System.out.print(r.getMetaData().getColumnLabel(i) + "=" + r.getString(i) + " ");
            System.out.println();
          }
        }
      } else System.out.println("Updated rows: " + s.getUpdateCount());
    }
  }
}
