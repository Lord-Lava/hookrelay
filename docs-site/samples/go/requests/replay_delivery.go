// Replay a dead-lettered delivery (POST /v1/deliveries/{deliveryId}/replay) with Go's standard
// library. API_BASE is the API's base URL, API_KEY your project API key, DELIVERY_ID the delivery's
// ID and IDEMPOTENCY_KEY your own ID for this replay, for example incident-4711-replay. Send the
// same IDEMPOTENCY_KEY and reason again to repeat the replay safely.
package main

import (
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"time"
)

func main() {
	idempotencyKey := os.Getenv("IDEMPOTENCY_KEY")
	if idempotencyKey == "" {
		fmt.Fprintln(os.Stderr, "Set IDEMPOTENCY_KEY to your own ID for this replay, for example incident-4711-replay.")
		os.Exit(1)
	}
	url := os.Getenv("API_BASE") + "/v1/deliveries/" + os.Getenv("DELIVERY_ID") + "/replay"
	request, err := http.NewRequest("POST", url, strings.NewReader(`{"reason":"receiver fixed"}`))
	if err != nil {
		panic(err)
	}
	request.Header.Set("X-Api-Key", os.Getenv("API_KEY"))
	request.Header.Set("Content-Type", "application/json")
	request.Header.Set("Idempotency-Key", idempotencyKey)
	client := &http.Client{Timeout: 10 * time.Second}
	response, err := client.Do(request)
	if err != nil {
		panic(err)
	}
	defer response.Body.Close()
	body, err := io.ReadAll(response.Body)
	if err != nil {
		panic(err)
	}
	fmt.Println(response.StatusCode, string(body))
}
