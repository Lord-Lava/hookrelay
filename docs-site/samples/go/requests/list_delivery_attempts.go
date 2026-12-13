// List a delivery's attempts (GET /v1/deliveries/{deliveryId}/attempts) with Go's standard library.
// API_BASE is the API's base URL, API_KEY your project API key and DELIVERY_ID the delivery's ID.
package main

import (
	"fmt"
	"io"
	"net/http"
	"os"
	"time"
)

func main() {
	url := os.Getenv("API_BASE") + "/v1/deliveries/" + os.Getenv("DELIVERY_ID") + "/attempts?limit=50"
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
