package com.autocut.repository;

import com.autocut.entity.ProviderSecretEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface ProviderSecretRepository extends JpaRepository<ProviderSecretEntity, Long> {
    Optional<ProviderSecretEntity> findByProviderAndSecretName(String provider, String secretName);
    List<ProviderSecretEntity> findAllBySecretName(String secretName);
}
