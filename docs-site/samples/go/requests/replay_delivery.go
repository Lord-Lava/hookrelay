// Replay a dead-lettered delivery (POST /v1/deliveries/{deliveryId}/replay) with Go's standard
// library. API_BASE is the API's base URL, API_KEY your project API key and DELIVERY_ID the
// delivery's ID. Send the same Idempotency-Key and reason again to repeat the replay safely.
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
	url := os.Getenv("API_BASE") + "/v1/deliveries/" + os.Getenv("DELIVERY_ID") + "/replay"
	request, err := http.NewRequest("POST", url, strings.NewReader(`{"reason":"receiver fixed"}`))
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
