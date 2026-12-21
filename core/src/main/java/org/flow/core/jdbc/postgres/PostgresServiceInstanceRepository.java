package org.flow.core.jdbc.postgres;

import java.util.List;

import org.jooq.Condition;

import org.flow.core.repositories.RepositoryBean;
import org.flow.core.server.ServiceInstance;
import org.flow.core.jdbc.repository.AbstractJdbcServiceInstanceRepository;
import org.flow.jdbc.FlowDatasourceEnabled;

import jakarta.inject.Inject;
import jakarta.inject.Named;

@RepositoryBean
@FlowDatasourceEnabled
public class PostgresServiceInstanceRepository extends AbstractJdbcServiceInstanceRepository {
    @Inject
    public PostgresServiceInstanceRepository(@Named("serviceinstance") PostgresRepository<ServiceInstance> repository) {
        super(repository);
    }

    /**
     * 使用服务实例生成表的全文字段构造筛选。
     *
     * @param query 全文查询文字
     * @return 服务实例全文筛选条件
     */
    @Override
    protected Condition findQueryCondition(String query) {
        return jdbcRepository.fullTextCondition(List.of(table().FULLTEXT), query);
    }
}
