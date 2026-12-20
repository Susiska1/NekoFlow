package awg

import (
	"encoding/hex"
	"errors"
	"strconv"
	"strings"

	"github.com/amnezia-vpn/amneziawg-go/v3/device"
)

// ValidateParameters is shared by Android's importer and the outbound. Only
// validated strings may be interpolated into the line-oriented device UAPI.
func ValidateParameters(params map[string]string) error {
	if len(params) == 0 {
		return errors.New("missing AmneziaWG parameters")
	}
	var headers [4]device.UintRange
	for i := range headers {
		headers[i].FromUint32(uint32(i+1), uint32(i+1))
	}
	var min, max uint64
	for k, v := range params {
		invalid := errors.New("invalid AmneziaWG parameter: " + k)
		switch k {
		case "jc", "jmin", "jmax", "s1", "s2", "s3", "s4":
			n, err := strconv.ParseUint(v, 10, 16)
			if err != nil || n > 1280 || (k == "jc" && n > 128) {
				return invalid
			}
			if k == "jmin" {
				min = n
			}
			if k == "jmax" {
				max = n
			}
		case "h1", "h2", "h3", "h4":
			if headers[k[1]-'1'].FromString(v) != nil {
				return invalid
			}
		case "i1", "i2", "i3", "i4", "i5":
			if !validSignature(v) {
				return invalid
			}
		default:
			return errors.New("unsupported AmneziaWG parameter")
		}
	}
	if min > max {
		return errors.New("AmneziaWG Jmin exceeds Jmax")
	}
	for i, h := range headers {
		for _, other := range headers[:i] {
			if h.Overlap(other) {
				return errors.New("overlapping AmneziaWG headers")
			}
		}
	}
	return nil
}

// Accept the five documented signature tags and bound the expanded packet
// before the device allocates any buffers. Never silently skip malformed text.
func validSignature(spec string) bool {
	if len(spec) > 8192 || strings.ContainsAny(spec, "\r\n") {
		return false
	}
	size := 0
	for spec = strings.Trim(spec, " \t"); spec != ""; {
		tag, rest, ok := strings.Cut(spec, ">")
		if !ok || !strings.HasPrefix(tag, "<") {
			return false
		}
		fields := strings.Fields(tag[1:])
		switch {
		case len(fields) == 1 && fields[0] == "t":
			size += 4
		case len(fields) == 2 && fields[0] == "b":
			hexBytes, ok := strings.CutPrefix(fields[1], "0x")
			if !ok || len(hexBytes) == 0 {
				return false
			}
			data, err := hex.DecodeString(hexBytes)
			if err != nil {
				return false
			}
			size += len(data)
		case len(fields) == 2 && (fields[0] == "r" || fields[0] == "rd" || fields[0] == "rc"):
			n, err := strconv.ParseUint(fields[1], 10, 16)
			if err != nil {
				return false
			}
			size += int(n)
		default:
			return false
		}
		if size > 1280 {
			return false
		}
		spec = strings.TrimLeft(rest, " \t")
	}
	return size > 0
}
