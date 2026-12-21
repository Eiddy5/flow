package org.flow.core.jdbc.postgres;

import org.flow.core.models.executions.ExecutionOutput;
import org.flow.core.repositories.RepositoryBean;
import org.flow.core.jdbc.repository.AbstractJdbcExecutionOutputRepository;
import org.flow.jdbc.FlowDatasourceEnabled;

import jakarta.inject.Named;

@RepositoryBean
@FlowDatasourceEnabled
public class PostgresExecutionOutputRepository extends AbstractJdbcExecutionOutputRepository {
    public PostgresExecutionOutputRepository(@Named("executionoutputs") PostgresRepository<ExecutionOutput> jdbcRepository) {
        super(jdbcRepository);
    }
}
