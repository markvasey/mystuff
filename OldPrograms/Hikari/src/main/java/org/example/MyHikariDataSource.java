package org.example;

import com.zaxxer.hikari.HikariConfig;

import java.sql.Connection;
import java.sql.SQLException;

public class MyHikariDataSource {

    private static final HikariConfig config = new HikariConfig();
    private static MyHikariDataSource ds;

    static {
        config.setJdbcUrl("jdbc:sqlServer://server-name:1433");
        config.addDataSourceProperty("database","db_name");
        config.addDataSourceProperty("encrypt",true);
        config.addDataSourceProperty("trustServerCertificate",false);
        config.addDataSourceProperty("hostNameCertificate","*.database.windows.net");
        config.addDataSourceProperty("loginTimeout",10);
        config.addDataSourceProperty("DisableStatementPooling",false);
        config.addDataSourceProperty("StatementPoolingCacheSize",250);
        config.addDataSourceProperty("EnablePrepareOnFirstPreparedStatementCall", true);
        config.addDataSourceProperty("ServerPrepareStatementDiscardThreshold",250);
    }

    public static void Close() {
        ds.Close();
    }

    public static Connection getConnection() {
        if(ds == null)
            ds = new MyHikariDataSource();

        return ds.getConnection();
    }
}
