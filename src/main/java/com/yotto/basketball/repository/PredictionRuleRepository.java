package com.yotto.basketball.repository;

import com.yotto.basketball.entity.PredictionRule;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface PredictionRuleRepository extends JpaRepository<PredictionRule, Long> {

    List<PredictionRule> findByUserIdOrderByUpdatedAtDesc(Long userId);

    Optional<PredictionRule> findByIdAndUserId(Long id, Long userId);

    long countByUserId(Long userId);
}
