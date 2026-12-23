package com.anode.factory.workorder;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

interface ScopedRepositories extends JpaRepository<ScopedRepository, ScopedRepository.Key> {

    List<ScopedRepository> findByWorkOrderIdOrderByPosition(UUID workOrderId);

    Optional<ScopedRepository> findFirstByRepositoryAndPrNumber(String repository, Long prNumber);

    boolean existsByWorkOrderId(UUID workOrderId);
}
