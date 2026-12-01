package com.github.rfdetoni.bjorm.nativesmoke;

import com.github.rfdetoni.bjorm.Bjorm;
import com.github.rfdetoni.bjorm.spring.BjormPages;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.UUID;

@SpringBootApplication
public class NativeSmokeApplication {
    public static void main(String[] args) {
        try (var context = SpringApplication.run(NativeSmokeApplication.class,args)) {
            check(context.isActive(),"active context");
        }
    }

    // Intentionally no EntityMapper bean: validates generated SPI discovery
    // through the real BJORM Boot auto-configuration inside a native binary.
    @Bean
    ApplicationRunner verify(Bjorm root, BjormPages pages, JdbcTemplate jdbc,
                             PlatformTransactionManager manager) {
        return args -> {
            jdbc.execute("CREATE SCHEMA bjorm_native_a");
            jdbc.execute("CREATE SCHEMA bjorm_native_b");
            try {
                for(String schema : new String[]{"bjorm_native_a","bjorm_native_b"})
                    jdbc.execute("CREATE TABLE "+schema+".bjorm_native_rows (id uuid PRIMARY KEY,label text,version integer NOT NULL)");
                var a=root.forTenant("bjorm_native_a");
                var b=root.forTenant("bjorm_native_b");
                UUID id=UUID.randomUUID();
                var tx=new TransactionTemplate(manager);
                tx.executeWithoutResult(status -> a.insertReturning(new NativeRow(id,"a",0)));
                b.insertReturning(new NativeRow(id,"b",0));
                check("a".equals(a.find(NativeRow.class,id).label()),"tenant A");
                check("b".equals(b.find(NativeRow.class,id).label()),"tenant B");
                UUID rolledBack=UUID.randomUUID();
                tx.executeWithoutResult(status -> {
                    a.insertReturning(new NativeRow(rolledBack,"rollback",0));
                    a.updateReturning(new NativeRow(id,"not committed",0));
                    status.setRollbackOnly();
                });
                check(a.find(NativeRow.class,rolledBack)==null,"Spring rollback insert");
                check("a".equals(a.find(NativeRow.class,id).label()),"Spring rollback update");
                check(a.count(NativeRow.class,WNativeRow.nativeRow.label.eq("a"))==1,"generated DSL");
                check(pages!=null,"paging auto-configuration");
                try {
                    root.find(NativeRow.class,id);
                    throw new AssertionError("missing tenant accepted");
                } catch (IllegalStateException expected) {
                    // Tenant-required access must fail closed.
                }
                System.out.println("PASS: native Spring AOT, generated mapper discovery, tenant isolation and transaction rollback");
            } finally {
                jdbc.execute("DROP SCHEMA bjorm_native_a CASCADE");
                jdbc.execute("DROP SCHEMA bjorm_native_b CASCADE");
            }
        };
    }
    private static void check(boolean ok,String reason) {
        if(!ok)throw new AssertionError(reason);
    }
}
