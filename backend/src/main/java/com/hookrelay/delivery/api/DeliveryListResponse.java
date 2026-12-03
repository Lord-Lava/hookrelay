package com.hookrelay.delivery.api;

import com.hookrelay.delivery.application.DeliveryQueryService.Page;
import com.hookrelay.delivery.domain.Delivery;
import java.util.List;

/**
 * A keyset page of deliveries, newest first.
 *
 * @param limit the page size that applied
 * @param nextCursor the opaque cursor of the next page; absent on the last page
 */
public record DeliveryListResponse(
    List<DeliveryResponse> deliveries, int limit, String nextCursor) {

  static DeliveryListResponse from(Page<Delivery> page) {
    return new DeliveryListResponse(
        page.items().stream().map(DeliveryResponse::from).toList(),
        page.limit(),
        page.nextCursor());
  }
}
