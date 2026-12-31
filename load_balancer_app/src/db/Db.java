
import java.sql.*;

public class Db {
    private static String env(String k, String def) {
        String v = System.getenv(k);
        return (v != null && !v.isBlank()) ? v : def;
    }

    public static Connection getConnection() throws Exception {
        String host = env("DB_HOST", "mysql");
        String port = env("DB_PORT", "3306");
        String db   = env("DB_NAME", "cloud");
        String user = env("DB_USER", "app");
        String pass = env("DB_PASSWORD", "app_password_123");

        String url  = "jdbc:mysql://" + host + ":" + port + "/" + db
                + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC";

        Class.forName("com.mysql.cj.jdbc.Driver");
        return DriverManager.getConnection(url, user, pass);
    }
}
