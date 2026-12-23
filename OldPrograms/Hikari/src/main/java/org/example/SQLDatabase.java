package org.example;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Date;

public class SQLDatabase {
    private static void CallSproc(){
        try(Connection connection = MyHikariDataSource.getConnection();
            CallableStatement cs = connection.prepareCall("{call foo(?,?,?,?)}")) {
            cs.setString("param1", "value");
            Object sqlTimeStamp = new java.sql.Timestamp(new Date(1234).getTime());
            cs.setObject("param2", sqlTimeStamp);
            cs.setNull("param3", Types.TIMESTAMP);
            cs.setInt("param4", 123);
            cs.execute();
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }
}
