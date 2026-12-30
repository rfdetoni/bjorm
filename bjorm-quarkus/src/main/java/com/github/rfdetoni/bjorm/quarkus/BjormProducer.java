package com.github.rfdetoni.bjorm.quarkus;

import com.github.rfdetoni.bjorm.Bjorm;
import com.github.rfdetoni.bjorm.BjormOptions;
import com.github.rfdetoni.bjorm.EntityMapper;
import com.github.rfdetoni.bjorm.SqlDialects;
import io.agroal.api.AgroalDataSource;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.enterprise.inject.Reserve;
import jakarta.inject.Singleton;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/** Optional CDI integration. Agroal/Narayana owns caller-managed JDBC transactions. */
@ApplicationScoped
public class BjormProducer {
    @Produces
    @Singleton // Bjorm is final; no normal-scoped client proxy is needed.
    @Reserve
    @Priority(0) // CDI 5 reserves must declare their own priority to be enabled.
    Bjorm bjorm(AgroalDataSource source, Instance<EntityMapper<?>> mappers,
                @ConfigProperty(name="bjorm.jdbc.query-timeout-seconds",defaultValue="30") int queryTimeoutSeconds,
                @ConfigProperty(name="bjorm.jdbc.max-buffered-rows",defaultValue="100000") int maxBufferedRows,
                @ConfigProperty(name="bjorm.jdbc.fetch-size",defaultValue="128") int fetchSize,
                @ConfigProperty(name="bjorm.jdbc.batch-size",defaultValue="256") int batchSize,
                @ConfigProperty(name="bjorm.dialect",defaultValue="postgresql") String dialectName,
                @ConfigProperty(name="bjorm.tenant.required",defaultValue="false") boolean tenantRequired,
                @ConfigProperty(name="quarkus.datasource.jdbc.transactions",defaultValue="enabled") String jdbcTransactions) {
        if(!"enabled".equalsIgnoreCase(jdbcTransactions) && !"xa".equalsIgnoreCase(jdbcTransactions))
            throw new IllegalStateException("BJORM requires the Agroal datasource to join JTA (transactions=enabled or xa)");
        // The application owns IAM and tenant pool selection. A custom CDI
        // producer can replace this default when dedicated DataSources are needed.
        EntityMapper<?>[] registered=mappers.stream().toArray(EntityMapper<?>[]::new);
        BjormOptions options=new BjormOptions(queryTimeoutSeconds,maxBufferedRows,fetchSize,batchSize);
        return tenantRequired
            ? Bjorm.tenantRequired(source,options,SqlDialects.named(dialectName),registered)
            : Bjorm.open(source,options,SqlDialects.named(dialectName),registered);
    }
}
