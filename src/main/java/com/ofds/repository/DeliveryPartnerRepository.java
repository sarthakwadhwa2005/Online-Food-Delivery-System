package com.ofds.repository;

import com.ofds.model.DeliveryPartner;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;

@Repository
public interface DeliveryPartnerRepository extends JpaRepository<DeliveryPartner, Long> {
    @Query(value = "select user_id from delivery_partners where user_id = :id for update", nativeQuery = true)
    Optional<Long> lockPartner(@Param("id") Long id);
    Optional<DeliveryPartner> findByEmail(String email);
    List<DeliveryPartner> findByAvailabilityStatusTrue();
}
