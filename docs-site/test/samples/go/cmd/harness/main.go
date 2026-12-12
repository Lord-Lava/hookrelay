// Runs the verification cases (cases.tsv) against samples/go/verify.go, which scripts/run-samples.ts
// copies into the webhooks package of this module.
package main

import (
	"bufio"
	"encoding/base64"
	"fmt"
	"os"
	"strconv"
	"strings"
	"time"

	"example.com/samples/webhooks"
)

func main() {
	file, err := os.Open(os.Args[1])
	if err != nil {
		fmt.Println("FAIL cannot read cases:", err)
		os.Exit(1)
	}
	defer file.Close()
	failures := 0
	scanner := bufio.NewScanner(file)
	for scanner.Scan() {
		fields := strings.Split(scanner.Text(), "\t")
		if len(fields) != 8 {
			fmt.Println("FAIL malformed case line")
			os.Exit(1)
		}
		body, err := base64.StdEncoding.DecodeString(fields[4])
		now, err2 := strconv.ParseInt(fields[6], 10, 64)
		if err != nil || err2 != nil {
			fmt.Println("FAIL malformed case", fields[0])
			os.Exit(1)
		}
		expected := fields[7] == "true"
		actual := webhooks.Verify(fields[1], fields[2], fields[3], body, fields[5], time.Unix(now, 0))
		if actual == expected {
			fmt.Println("PASS", fields[0])
		} else {
			failures++
			fmt.Printf("FAIL %s (expected %v, got %v)\n", fields[0], expected, actual)
		}
	}
	if failures > 0 {
		os.Exit(1)
	}
}
