package com.ofds.repository;

import com.ofds.model.*;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;

@Repository
public interface OrderRepository extends JpaRepository<Order, Long> {
    @Query(value = "select order_id from orders where order_id = :id for update", nativeQuery = true)
    Optional<Long> lockOrder(@Param("id") Long id);
    List<Order> findByCustomerOrderByOrderDateDesc(Customer customer);
    List<Order> findByRestaurant(Restaurant restaurant);
    List<Order> findByDeliveryPartner(DeliveryPartner deliveryPartner);
    List<Order> findByStatus(OrderStatus status);
    List<Order> findByRestaurantAndStatus(Restaurant restaurant, OrderStatus status);
}
