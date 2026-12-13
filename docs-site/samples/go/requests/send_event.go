// Send one event (POST /v1/events) with Go's standard library. API_BASE is the API's base URL and
// API_KEY your project API key. Send the same Idempotency-Key again to repeat the request safely.
package main

import (
	"crypto/rand"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"time"
)

func main() {
	url := os.Getenv("API_BASE") + "/v1/events"
	request, err := http.NewRequest("POST", url, strings.NewReader(`{"eventType":"order.created","data":{"amount":"10.00","currency":"EUR"}}`))
	if err != nil {
		panic(err)
	}
	request.Header.Set("X-Api-Key", os.Getenv("API_KEY"))
	request.Header.Set("Content-Type", "application/json")
	request.Header.Set("Idempotency-Key", rand.Text())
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
