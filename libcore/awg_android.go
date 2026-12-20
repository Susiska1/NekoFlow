package libcore

import (
	"encoding/json"
	"libcore/awg"
)

// ValidateAwgParameters checks non-secret profile fields before import.
func ValidateAwgParameters(raw string) bool {
	var params map[string]string
	return json.Unmarshal([]byte(raw), &params) == nil && awg.ValidateParameters(params) == nil
}
