// Package webhooks verifies a webhook signature with Go's standard library (no dependencies).
// Pass the raw request body bytes, never re-serialized JSON.
package webhooks

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"strconv"
	"strings"
	"time"
)

const toleranceSeconds = 300

// DecodeSecret returns the 32-byte HMAC key of a whsec_ secret, in the standard alphabet or the
// legacy URL-safe alphabet without padding.
func DecodeSecret(secret string) ([]byte, error) {
	encoded := strings.TrimRight(strings.TrimPrefix(secret, "whsec_"), "=")
	if strings.ContainsAny(encoded, "-_") {
		return base64.RawURLEncoding.DecodeString(encoded)
	}
	return base64.RawStdEncoding.DecodeString(encoded)
}

// Verify returns true only for a valid signature with a fresh timestamp. now is the current time;
// pass time.Now() in production.
func Verify(secret, id, timestamp string, rawBody []byte, signatureHeader string, now time.Time) bool {
	sentAt, err := strconv.ParseInt(timestamp, 10, 64)
	if err != nil || sentAt < 0 {
		return false
	}
	if delta := now.Unix() - sentAt; delta > toleranceSeconds || delta < -toleranceSeconds {
		return false
	}
	key, err := DecodeSecret(secret)
	if err != nil {
		return false
	}
	mac := hmac.New(sha256.New, key)
	mac.Write([]byte(id + "." + timestamp + "."))
	mac.Write(rawBody)
	expected := []byte(base64.StdEncoding.EncodeToString(mac.Sum(nil)))
	for _, item := range strings.Split(signatureHeader, " ") {
		if signature, ok := strings.CutPrefix(item, "v1,"); ok && hmac.Equal([]byte(signature), expected) {
			return true
		}
	}
	return false
}
