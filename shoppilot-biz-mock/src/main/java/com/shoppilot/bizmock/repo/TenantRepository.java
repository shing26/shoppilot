package com.shoppilot.bizmock.repo;

import com.shoppilot.bizmock.domain.Tenant;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TenantRepository extends JpaRepository<Tenant, String> {

    /** 公共目录/平台列表：按状态取全部，调用方决定映射与过滤。 */
    java.util.List<Tenant> findByStatusOrderByIdAsc(String status);

    /** 平台列表要看到全部状态（含 DRAFT/DISABLED）。 */
    @Override
    java.util.List<Tenant> findAll();
}
