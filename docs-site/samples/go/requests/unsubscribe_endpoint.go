// Remove an endpoint's subscription to an event type (DELETE
// /v1/endpoints/{endpointId}/subscriptions/{eventType}) with Go's standard library. API_BASE is the
// API's base URL, API_KEY your project API key, ENDPOINT_ID the endpoint's ID and EVENT_TYPE the
// event type, for example order.created.
package main

import (
	"fmt"
	"io"
	"net/http"
	"os"
	"time"
)

func main() {
	url := os.Getenv("API_BASE") + "/v1/endpoints/" + os.Getenv("ENDPOINT_ID") + "/subscriptions/" + os.Getenv("EVENT_TYPE")
	request, err := http.NewRequest("DELETE", url, nil)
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
