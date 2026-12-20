package awg

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"net"
	"net/http"
	"net/netip"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
)

func TestIPC(t *testing.T) {
	dummy := base64.StdEncoding.EncodeToString(make([]byte, 32))
	o := Options{PrivateKey: dummy, PeerPublicKey: dummy, ServerOptions: option.ServerOptions{Server: "localhost", ServerPort: 12345}, AllowedIPs: []netip.Prefix{netip.MustParsePrefix("0.0.0.0/0")}, LocalAddress: []netip.Prefix{netip.MustParsePrefix("192.0.2.1/32")}, Parameters: map[string]string{"h1": "4294967295"}, Keepalive: 25}
	cfg, err := o.ipc()
	if err != nil || !strings.Contains(cfg, "h1=4294967295\n") || !strings.Contains(cfg, "persistent_keepalive_interval=25\n") {
		t.Fatal("valid parameters rejected")
	}
	o.Parameters = map[string]string{"h1": "100-200", "h2": "201-201", "s3": "5", "s4": "10", "i5": "<b 0xA0> <rd 3><rc 4><t><r 1268>"}
	cfg, err = o.ipc()
	if err != nil {
		t.Fatal(err)
	}
	for k, v := range o.Parameters {
		if !strings.Contains(cfg, k+"="+v+"\n") {
			t.Errorf("lost %s", k)
		}
	}
	for i, params := range []map[string]string{
		nil, {"jc": "-1"}, {"s3": "1281"}, {"h1": "1\nlisten_port=1"}, {"h1": "4294967296"},
		{"h1": "10-5"}, {"h1": "10-20", "h4": "20-30"}, {"h1": "1-2"}, {"jmin": "5", "jmax": "3"},
		{"i6": "<t>"}, {"i1": "<t>\nlisten_port=1"}, {"i2": "<b 0x0>"}, {"i3": "<b 0xgg>"},
		{"i4": "<r 1277><t>"}, {"i5": "<t>extra"}, {"i1": "<r -1>"}, {"i1": "<t 2>"}, {"i1": "<d>"},
	} {
		o.Parameters = params
		if _, err := o.ipc(); err == nil {
			t.Errorf("invalid parameters accepted at index %d", i)
		}
	}
}

// An opt-in integration test. Supply a private JSON Options file outside the
// checkout. An HTTPS response requires the peer to provide IPv4 connectivity.
func TestPeer(t *testing.T) {
	path := os.Getenv("NEKOFLOW_TEST_AWG")
	if path == "" {
		t.Skip("no test peer configured")
	}
	raw, err := os.ReadFile(path)
	var o Options
	if err != nil || json.Unmarshal(raw, &o) != nil {
		t.Fatal("invalid test fixture")
	}
	for i := 0; i < 2; i++ {
		t.Run([]string{"connect", "reconnect"}[i], func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
			defer cancel()
			out, err := newOutbound(ctx, nil, log.NewNOPFactory().Logger(), "test", o)
			if err != nil {
				t.Fatal("could not create outbound")
			}
			c := out.(*client)
			defer c.Close()
			if err = c.Start(adapter.StartStatePostStart); err != nil {
				t.Fatal("could not start outbound")
			}
			tr := &http.Transport{DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
				return c.DialContext(ctx, network, M.ParseSocksaddr(addr))
			}}
			defer tr.CloseIdleConnections()
			req, _ := http.NewRequestWithContext(ctx, "GET", "https://1.1.1.1/cdn-cgi/trace", nil)
			resp, err := tr.RoundTrip(req)
			if err != nil {
				t.Fatal("HTTPS over tunnel failed")
			}
			resp.Body.Close()
			if resp.StatusCode != 200 {
				t.Fatalf("HTTPS status %d", resp.StatusCode)
			}
		})
	}
}
