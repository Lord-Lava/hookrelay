// Create an endpoint (POST /v1/endpoints) with Go's standard library. API_BASE is the API's base
// URL and API_KEY your project API key. The response shows the endpoint's signing secret once:
// store it in your secret manager.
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
	url := os.Getenv("API_BASE") + "/v1/endpoints"
	request, err := http.NewRequest("POST", url, strings.NewReader(`{"url":"https://receiver.example.com/webhooks","description":"Orders"}`))
	if err != nil {
		panic(err)
	}
	request.Header.Set("X-Api-Key", os.Getenv("API_KEY"))
	request.Header.Set("Content-Type", "application/json")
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
