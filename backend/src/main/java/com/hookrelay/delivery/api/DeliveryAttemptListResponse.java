package com.hookrelay.delivery.api;

import com.hookrelay.delivery.application.DeliveryQueryService.Page;
import com.hookrelay.delivery.domain.DeliveryAttempt;
import java.util.List;

/**
 * A keyset page of a delivery's attempts, by ascending attempt number across all cycles.
 *
 * @param limit the page size that applied
 * @param nextCursor the opaque cursor of the next page; absent on the last page
 */
public record DeliveryAttemptListResponse(
    List<DeliveryAttemptResponse> attempts, int limit, String nextCursor) {

  static DeliveryAttemptListResponse from(Page<DeliveryAttempt> page) {
    return new DeliveryAttemptListResponse(
        page.items().stream().map(DeliveryAttemptResponse::from).toList(),
        page.limit(),
        page.nextCursor());
  }
}
