// Send one event (POST /v1/events) with Go's standard library. API_BASE is the API's base URL,
// API_KEY your project API key and IDEMPOTENCY_KEY your own ID for this event, for example
// order-1234-created. Send the same IDEMPOTENCY_KEY again to repeat the request safely.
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
		fmt.Fprintln(os.Stderr, "Set IDEMPOTENCY_KEY to your own ID for this event, for example order-1234-created.")
		os.Exit(1)
	}
	url := os.Getenv("API_BASE") + "/v1/events"
	request, err := http.NewRequest("POST", url, strings.NewReader(`{"eventType":"order.created","data":{"amount":"10.00","currency":"EUR"}}`))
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
