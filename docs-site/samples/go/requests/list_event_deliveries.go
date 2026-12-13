// List the deliveries of one event (GET /v1/events/{eventId}/deliveries) with Go's standard
// library. API_BASE is the API's base URL, API_KEY your project API key and EVENT_ID the event's
// ID.
package main

import (
	"fmt"
	"io"
	"net/http"
	"os"
	"time"
)

func main() {
	url := os.Getenv("API_BASE") + "/v1/events/" + os.Getenv("EVENT_ID") + "/deliveries?limit=20"
	request, err := http.NewRequest("GET", url, nil)
	if err != nil {
		panic(err)
	}
	request.Header.Set("X-Api-Key", os.Getenv("API_KEY"))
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
