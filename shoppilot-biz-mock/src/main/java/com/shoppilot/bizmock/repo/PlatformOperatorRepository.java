package com.shoppilot.bizmock.repo;

import com.shoppilot.bizmock.domain.PlatformOperator;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface PlatformOperatorRepository extends JpaRepository<PlatformOperator, String> {

    Optional<PlatformOperator> findByUsername(String username);
}
