package com.github.rfdetoni.bjorm.quarkus;

import com.github.rfdetoni.bjorm.Bjorm;
import com.github.rfdetoni.bjorm.BjormException;
import com.github.rfdetoni.bjorm.EntityMapper;
import io.agroal.api.AgroalDataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.transaction.Transactional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@QuarkusTest
@TestProfile(BjormQuarkusTest.DatabaseProfile.class)
class BjormQuarkusTest {
    private static final String TABLE="bjorm_quarkus_test_rows";

    record Row(long id,String label) {}

    public static class DatabaseProfile implements QuarkusTestProfile {
        static String url() {
            return System.getenv().getOrDefault("BJORM_TEST_JDBC_URL",
                System.getenv().getOrDefault("BJORM_INTEGRATION_JDBC_URL",""));
        }
        static boolean postgres() {return !url().isBlank();}
        @Override public Map<String,String> getConfigOverrides() {
            String url=postgres()?url():"jdbc:h2:mem:bjorm_quarkus;DB_CLOSE_DELAY=-1";
            if(postgres()&&!url.startsWith("jdbc:postgresql:"))
                throw new IllegalArgumentException("BJORM Quarkus PostgreSQL test requires a disposable PostgreSQL database");
            return Map.of(
                "quarkus.datasource.db-kind",postgres()?"postgresql":"h2",
                "quarkus.datasource.jdbc.url",url,
                "quarkus.datasource.username",postgres()?System.getenv().getOrDefault("BJORM_TEST_USER",
                    System.getenv().getOrDefault("BJORM_INTEGRATION_USER","bjorm")):"sa",
                "quarkus.datasource.password",postgres()?System.getenv().getOrDefault("BJORM_TEST_PASSWORD",
                    System.getenv().getOrDefault("BJORM_INTEGRATION_PASSWORD","bjorm_test")):"",
                "quarkus.datasource.jdbc.transactions","enabled",
                "quarkus.datasource.jdbc.min-size","0",
                "quarkus.datasource.jdbc.max-size","1",
                "quarkus.datasource.devservices.enabled","false",
                "bjorm.jdbc.batch-size","32");
        }
    }

    static final class Mapper implements EntityMapper<Row> {
        @Override public Class<Row> type(){return Row.class;}
        @Override public String table(){return TABLE;}
        @Override public String insertSql(){return "INSERT INTO "+TABLE+" (id,label) VALUES (?,?)";}
        @Override public String selectSql(){return "SELECT id,label FROM "+TABLE+" WHERE id=?";}
        @Override public String selectAllSql(){return "SELECT id,label FROM "+TABLE;}
        @Override public String updateSql(){return "UPDATE "+TABLE+" SET label=? WHERE id=?";}
        @Override public String deleteSql(){return "DELETE FROM "+TABLE+" WHERE id=?";}
        @Override public void bindInsert(PreparedStatement ps,Row row)throws SQLException {
            ps.setLong(1,row.id());ps.setString(2,row.label());
        }
        @Override public void bindUpdate(PreparedStatement ps,Row row)throws SQLException {
            ps.setString(1,row.label());ps.setLong(2,row.id());
        }
        @Override public void bindId(PreparedStatement ps,int index,Object id)throws SQLException {
            ps.setLong(index,((Number)id).longValue());
        }
        @Override public Long id(Row row){return row.id();}
        @Override public Row read(ResultSet rs)throws SQLException {return new Row(rs.getLong(1),rs.getString(2));}
    }

    @ApplicationScoped
    public static class Mappers {
        @Produces @Singleton EntityMapper<Row> rowMapper(){return new Mapper();}
    }

    @ApplicationScoped
    public static class TransactionalWork {
        @Inject Bjorm db;

        @Transactional
        public void write(boolean fail) {
            db.batchInsert(List.of(new Row(1,"one"),new Row(2,"two")));
            assertEquals(new Row(1,"one"),db.find(Row.class,1L));
            assertThrows(IllegalStateException.class,()->db.tx(tx->{}));
            if(fail)throw new IllegalStateException("rollback test");
        }
    }

    @Inject AgroalDataSource source;
    @Inject Instance<EntityMapper<?>> mappers;
    @Inject Bjorm db;
    @Inject TransactionalWork work;

    private void ddl(String... statements)throws SQLException {
        try(Connection c=source.getConnection();Statement s=c.createStatement()) {
            for(String sql:statements)s.execute(sql);
        }
    }

    @BeforeEach void prepareDatabase()throws SQLException {
        ddl("DROP TABLE IF EXISTS "+TABLE,
            "CREATE TABLE "+TABLE+" (id bigint PRIMARY KEY,label varchar(100) NOT NULL)");
    }

    @Test void rejectsDisabledTransactionIntegrationBeforeOpeningDatasource() {
        assertThrows(IllegalStateException.class,()->new BjormProducer().bjorm(null,null,
            30,100_000,128,256,"postgresql",false,"disabled"));
    }

    @Test void cdiOptionsAndAgroalJtaCommitRollback()throws SQLException {
        assertEquals(32,db.options().batchSize());
        assertThrows(IllegalStateException.class,()->work.write(true));
        assertNull(db.find(Row.class,1L));
        assertNull(db.find(Row.class,2L));
        work.write(false);
        assertEquals(new Row(1,"one"),db.find(Row.class,1L));
        assertEquals(new Row(2,"two"),db.find(Row.class,2L));
        db.tx(tx->tx.insertReturning(new Row(3,"explicit-owned")));
        assertEquals(new Row(3,"explicit-owned"),db.find(Row.class,3L));
        try(Connection c=source.getConnection()){assertTrue(c.getAutoCommit());}
    }

    @Test void postgresTenantScopeCannotLeakThroughPooledConnection()throws SQLException {
        assumeTrue(DatabaseProfile.postgres(),"Requires disposable PostgreSQL; H2 covers JTA but not SET LOCAL search_path");
        String prefix="bjorm_q_"+UUID.randomUUID().toString().replace("-","");
        String tenantA=prefix+"_a",tenantB=prefix+"_b",missing=prefix+"_missing";
        ddl("CREATE SCHEMA "+tenantA,"CREATE SCHEMA "+tenantB,"CREATE SCHEMA "+missing,
            "CREATE TABLE "+tenantA+"."+TABLE+" (id bigint PRIMARY KEY,label varchar(100) NOT NULL)",
            "CREATE TABLE "+tenantB+"."+TABLE+" (id bigint PRIMARY KEY,label varchar(100) NOT NULL)");
        try {
            Bjorm root=new BjormProducer().bjorm(source,mappers,30,100_000,128,32,"postgresql",true,"enabled");
            Bjorm a=root.forTenant(tenantA),b=root.forTenant(tenantB);
            assertThrows(IllegalStateException.class,()->root.find(Row.class,1L));
            assertThrows(IllegalArgumentException.class,()->root.forTenant("public"));
            assertThrows(IllegalStateException.class,()->a.forTenant(tenantB));
            assertThrows(SecurityException.class,()->a.query("SELECT 1",rs->rs.getInt(1)));
            db.insertReturning(new Row(1,"public"));
            QuarkusTransaction.requiringNew().run(()->a.insertReturning(new Row(1,"tenant-a")));
            QuarkusTransaction.requiringNew().run(()->b.insertReturning(new Row(1,"tenant-b")));
            assertThrows(IllegalStateException.class,()->QuarkusTransaction.requiringNew().run(()-> {
                a.batchInsert(List.of(new Row(2,"rollback")));
                throw new IllegalStateException("tenant rollback test");
            }));
            assertNull(a.find(Row.class,2L));
            assertEquals(new Row(1,"tenant-a"),a.find(Row.class,1L));
            assertEquals(new Row(1,"tenant-b"),b.find(Row.class,1L));
            assertThrows(BjormException.class,()->root.forTenant(missing).find(Row.class,1L));
            // Pool size one forces reuse of the connection after commit/rollback.
            assertEquals(new Row(1,"public"),db.find(Row.class,1L));
            try(Connection c=source.getConnection();Statement s=c.createStatement();
                ResultSet rs=s.executeQuery("SELECT current_schema()")) {
                assertTrue(rs.next());assertEquals("public",rs.getString(1));
            }
        }finally {
            ddl("DROP TABLE IF EXISTS "+tenantA+"."+TABLE,"DROP TABLE IF EXISTS "+tenantB+"."+TABLE,
                "DROP SCHEMA IF EXISTS "+tenantA,"DROP SCHEMA IF EXISTS "+tenantB,"DROP SCHEMA IF EXISTS "+missing);
        }
    }
}
