package org.flow.core.jdbc.postgres;

import org.flow.core.models.executions.TaskOutput;
import org.flow.core.repositories.RepositoryBean;
import org.flow.core.jdbc.repository.AbstractJdbcTaskOutputRepository;
import org.flow.jdbc.FlowDatasourceEnabled;

import jakarta.inject.Named;

@RepositoryBean
@FlowDatasourceEnabled
public class PostgresTaskOutputRepository extends AbstractJdbcTaskOutputRepository {
    public PostgresTaskOutputRepository(@Named("taskoutputs") PostgresRepository<TaskOutput> jdbcRepository) {
        super(jdbcRepository);
    }
}
