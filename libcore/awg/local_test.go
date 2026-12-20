//go:build with_gvisor && with_wireguard

package awg

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"fmt"
	"net"
	"net/netip"
	"testing"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
	"github.com/amnezia-vpn/amneziawg-go/v3/device"
	"github.com/amnezia-vpn/amneziawg-go/v3/tun"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	wg "github.com/sagernet/sing-box/protocol/wireguard"
	"github.com/sagernet/sing-box/transport/wireguard"
	M "github.com/sagernet/sing/common/metadata"
	wgconn "github.com/sagernet/wireguard-go/conn"
	wgdevice "github.com/sagernet/wireguard-go/device"
)

// Both engines use the same endpoint methods but distinct named bind types.
// Keep the test server strictly on loopback, including during reconnects.
type localBind[E conn.Endpoint] struct {
	socket     *net.UDPConn
	parse      func(string) (E, error)
	signatures chan struct{}
}

func (b *localBind[E]) open() (uint16, error) {
	s, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		return 0, err
	}
	b.socket = s
	return s.LocalAddr().(*net.UDPAddr).AddrPort().Port(), nil
}
func (b *localBind[E]) read(bufs [][]byte, sizes []int, eps []E) (int, error) {
	n, addr, err := b.socket.ReadFromUDPAddrPort(bufs[0])
	if err != nil {
		return 0, err
	}
	if bytes.Equal(bufs[0][:n], []byte("test")) {
		select {
		case b.signatures <- struct{}{}:
		default:
		}
	}
	sizes[0] = n
	eps[0], err = b.parse(addr.String())
	return 1, err
}
func (b *localBind[E]) Send(bufs [][]byte, ep E) error {
	addr, err := netip.ParseAddrPort(ep.DstToString())
	if err != nil {
		return err
	}
	for _, p := range bufs {
		if _, err = b.socket.WriteToUDPAddrPort(p, addr); err != nil {
			return err
		}
	}
	return nil
}
func (b *localBind[E]) Close() error {
	if b.socket != nil {
		return b.socket.Close()
	}
	return nil
}
func (b *localBind[E]) ParseEndpoint(s string) (E, error) { return b.parse(s) }
func (*localBind[E]) SetMark(uint32) error                { return nil }
func (*localBind[E]) BatchSize() int                      { return 1 }

type awgServerBind struct{ *localBind[conn.Endpoint] }

func (b awgServerBind) Open(uint16) ([]conn.ReceiveFunc, uint16, error) {
	port, err := b.open()
	return []conn.ReceiveFunc{b.read}, port, err
}

type wgServerBind struct{ *localBind[wgconn.Endpoint] }

func (b wgServerBind) Open(uint16) ([]wgconn.ReceiveFunc, uint16, error) {
	port, err := b.open()
	return []wgconn.ReceiveFunc{b.read}, port, err
}
func (wgServerBind) SetReservedForEndpoint(netip.AddrPort, [3]byte) {}

func TestLocalPeers(t *testing.T) {
	for _, tc := range []struct {
		name   string
		server string
		client map[string]string
	}{
		{"WireGuard", "", nil},
		{"AWG1.0", "s1=12\ns2=14\nh1=500\nh2=501\n", map[string]string{"s1": "12", "s2": "14", "h1": "500", "h2": "501", "jc": "2", "jmin": "8", "jmax": "16"}},
		{"AWG1.5", "h1=600\nh2=601\n", map[string]string{"h1": "600", "h2": "601", "i1": "<b 0x74657374>", "i2": "<r 8><rd 3><rc 2><t>"}},
		{"AWG2.0", "h1=700-799\nh2=800-899\nh3=900-999\nh4=1000-1099\ns3=5\ns4=9\n", map[string]string{"h1": "700-799", "h2": "800-899", "h3": "900-999", "h4": "1000-1099", "s3": "5", "s4": "9", "i1": "<b 0x74657374>"}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ctx := t.Context()
			logger := log.NewNOPFactory().Logger()
			serverIP := netip.MustParsePrefix("192.0.2.1/32")
			clientIP := netip.MustParsePrefix("192.0.2.2/32")
			stack, err := wireguard.NewDevice(wireguard.DeviceOptions{Context: ctx, Logger: logger, MTU: 1420, Address: []netip.Prefix{serverIP}, AllowedAddress: []netip.Prefix{clientIP}})
			if err != nil {
				t.Fatal(err)
			}
			var server interface {
				IpcSet(string) error
				Up() error
				Close()
			}
			var addr func() net.Addr
			signatures := make(chan struct{}, 1)
			if tc.client == nil {
				bind := wgServerBind{&localBind[wgconn.Endpoint]{parse: new(wgconn.StdNetBind).ParseEndpoint}}
				server = wgdevice.NewDevice(ctx, stack, bind, wgdevice.NewLogger(wgdevice.LogLevelSilent, ""), 1)
				addr = func() net.Addr { return bind.socket.LocalAddr() }
			} else {
				bind := awgServerBind{&localBind[conn.Endpoint]{parse: new(conn.StdNetBind).ParseEndpoint, signatures: signatures}}
				server = device.NewDevice(&stackTun{Device: stack, events: make(chan tun.Event)}, bind, device.NewLogger(device.LogLevelSilent, ""))
				addr = func() net.Addr { return bind.socket.LocalAddr() }
			}
			defer server.Close()
			generate := func() *ecdh.PrivateKey {
				k, err := ecdh.X25519().GenerateKey(rand.Reader)
				if err != nil {
					t.Fatal(err)
				}
				return k
			}
			s, c := generate(), generate()
			cfg := fmt.Sprintf("private_key=%x\n%spublic_key=%x\nallowed_ip=%s\n", s.Bytes(), tc.server, c.PublicKey().Bytes(), clientIP)
			if server.IpcSet(cfg) != nil || server.Up() != nil {
				t.Fatal("server setup failed")
			}
			pc, err := stack.ListenPacket(ctx, M.Socksaddr{Addr: clientIP.Addr()})
			if err != nil {
				t.Fatal(err)
			}
			defer pc.Close()
			o := Options{ServerOptions: option.ServerOptions{Server: "127.0.0.1", ServerPort: uint16(addr().(*net.UDPAddr).Port)}, LocalAddress: []netip.Prefix{clientIP}, AllowedIPs: []netip.Prefix{serverIP}, PrivateKey: base64.StdEncoding.EncodeToString(c.Bytes()), PeerPublicKey: base64.StdEncoding.EncodeToString(s.PublicKey().Bytes()), Parameters: tc.client}
			for _, attempt := range []string{"connect", "reconnect"} {
				if attempt == "reconnect" {
					// Both engines rate-limit new initiations for the same peer.
					time.Sleep(2 * device.HandshakeInitationRate)
				}
				t.Run(attempt, func(t *testing.T) {
					ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
					defer cancel()
					var out adapter.Outbound
					if tc.client == nil {
						out, err = wg.NewOutbound(ctx, nil, logger, "test", option.LegacyWireGuardOutboundOptions{ServerOptions: o.ServerOptions, LocalAddress: o.LocalAddress, PrivateKey: o.PrivateKey, PeerPublicKey: o.PeerPublicKey})
					} else {
						out, err = newOutbound(ctx, nil, logger, "test", o)
					}
					if err != nil {
						t.Fatal(err)
					}
					defer out.(interface{ Close() error }).Close()
					for _, stage := range []adapter.StartStage{adapter.StartStateStart, adapter.StartStatePostStart} {
						if err := out.(interface {
							Start(adapter.StartStage) error
						}).Start(stage); err != nil {
							t.Fatal(err)
						}
					}
					sock, err := out.DialContext(ctx, "udp", M.ParseSocksaddr(pc.LocalAddr().String()))
					if err != nil {
						t.Fatal(err)
					}
					defer sock.Close()
					deadline, _ := ctx.Deadline()
					pc.SetDeadline(deadline)
					sock.SetDeadline(deadline)
					if _, err := sock.Write([]byte(attempt)); err != nil {
						t.Fatal(err)
					}
					buf := make([]byte, 128)
					n, from, err := pc.ReadFrom(buf)
					if err != nil || string(buf[:n]) != attempt {
						t.Fatalf("request failed: %v", err)
					}
					if _, err := pc.WriteTo([]byte("reply:"+attempt), from); err != nil {
						t.Fatal(err)
					}
					n, err = sock.Read(buf)
					if err != nil || string(buf[:n]) != "reply:"+attempt {
						t.Fatalf("reply failed: %v", err)
					}
					if tc.client["i1"] != "" {
						select {
						case <-signatures:
						default:
							t.Fatal("missing signature packet")
						}
					}
				})
			}
		})
	}
}
