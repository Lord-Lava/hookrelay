package com.hookrelay.delivery.api;

import com.hookrelay.delivery.application.DeliveryQueryService.Page;
import com.hookrelay.delivery.domain.DeliveryCycle;
import java.util.List;

/**
 * A keyset page of a delivery's cycles, by ascending cycle number.
 *
 * @param limit the page size that applied
 * @param nextCursor the opaque cursor of the next page; absent on the last page
 */
public record DeliveryCycleListResponse(
    List<DeliveryCycleResponse> cycles, int limit, String nextCursor) {

  static DeliveryCycleListResponse from(Page<DeliveryCycle> page) {
    return new DeliveryCycleListResponse(
        page.items().stream().map(DeliveryCycleResponse::from).toList(),
        page.limit(),
        page.nextCursor());
  }
}
