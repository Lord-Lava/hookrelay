// List an endpoint's subscriptions (GET /v1/endpoints/{endpointId}/subscriptions) with Go's
// standard library. API_BASE is the API's base URL, API_KEY your project API key and ENDPOINT_ID
// the endpoint's ID.
package main

import (
	"fmt"
	"io"
	"net/http"
	"os"
	"time"
)

func main() {
	url := os.Getenv("API_BASE") + "/v1/endpoints/" + os.Getenv("ENDPOINT_ID") + "/subscriptions?page=0&size=20"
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
