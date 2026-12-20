// Package awg provides a single-peer AmneziaWG outbound backed by sing-box's
// userspace IP stack and dialer (including Android VPN socket protection).
package awg

import (
	"context"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
	"github.com/amnezia-vpn/amneziawg-go/v3/device"
	"github.com/amnezia-vpn/amneziawg-go/v3/tun"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/transport/wireguard"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

const Type = "amneziawg"

type Options struct {
	option.DialerOptions
	option.ServerOptions
	LocalAddress  []netip.Prefix    `json:"local_address"`
	PrivateKey    string            `json:"private_key"`
	PeerPublicKey string            `json:"peer_public_key"`
	PreSharedKey  string            `json:"pre_shared_key,omitempty"`
	MTU           uint32            `json:"mtu,omitempty"`
	AllowedIPs    []netip.Prefix    `json:"allowed_ips"`
	Keepalive     uint16            `json:"keepalive,omitempty"`
	Parameters    map[string]string `json:"awg"`
}

func Register(registry *outbound.Registry) {
	outbound.Register[Options](registry, Type, newOutbound)
}

type client struct {
	outbound.Adapter
	dns    adapter.DNSRouter
	stack  wireguard.Device
	device *device.Device
	config string
}

func key(value string) (string, error) {
	raw, err := base64.StdEncoding.DecodeString(value)
	if err != nil || len(raw) != 32 {
		return "", errors.New("invalid AmneziaWG key")
	}
	return hex.EncodeToString(raw), nil
}

func (o Options) ipc() (string, error) {
	if len(o.LocalAddress) == 0 || len(o.AllowedIPs) == 0 || o.ServerPort == 0 || o.Server == "" {
		return "", errors.New("missing AmneziaWG address or peer")
	}
	priv, err := key(o.PrivateKey)
	if err != nil {
		return "", err
	}
	pub, err := key(o.PeerPublicKey)
	if err != nil {
		return "", err
	}
	var b strings.Builder
	fmt.Fprintln(&b, "private_key="+priv)
	if len(o.Parameters) == 0 {
		return "", errors.New("missing AmneziaWG parameters")
	}
	for k, v := range o.Parameters {
		switch k {
		case "jc", "jmin", "jmax", "s1", "s2", "h1", "h2", "h3", "h4":
			n, err := strconv.ParseUint(v, 10, 32)
			if err != nil || (k[0] != 'h' && n > 1280) || (k == "jc" && n > 128) {
				return "", errors.New("invalid AmneziaWG parameter: " + k)
			}
			fmt.Fprintf(&b, "%s=%d\n", k, n)
		default:
			return "", errors.New("unsupported AmneziaWG parameter")
		}
	}
	fmt.Fprintln(&b, "public_key="+pub)
	if o.PreSharedKey != "" {
		psk, err := key(o.PreSharedKey)
		if err != nil {
			return "", err
		}
		fmt.Fprintln(&b, "preshared_key="+psk)
	}
	// The bind uses a single connected UDP socket; hostname resolution belongs
	// to the protected sing-box dialer. The endpoint is only a local peer ID.
	fmt.Fprintln(&b, "endpoint=127.0.0.1:1")
	for _, ip := range o.AllowedIPs {
		fmt.Fprintln(&b, "allowed_ip="+ip.String())
	}
	fmt.Fprintf(&b, "persistent_keepalive_interval=%d\n", o.Keepalive)
	return b.String(), nil
}

func newOutbound(ctx context.Context, _ adapter.Router, logger log.ContextLogger, tag string, o Options) (adapter.Outbound, error) {
	config, err := o.ipc()
	if err != nil {
		return nil, err
	}
	if o.MTU == 0 {
		o.MTU = 1420
	}
	if o.MTU < 576 || o.MTU > 65535 {
		return nil, errors.New("invalid AmneziaWG MTU")
	}
	d, err := dialer.NewWithOptions(dialer.Options{Context: ctx, Options: o.DialerOptions, RemoteIsDomain: o.ServerIsDomain(), ResolverOnDetour: true})
	if err != nil {
		return nil, err
	}
	stack, err := wireguard.NewDevice(wireguard.DeviceOptions{Context: ctx, Logger: logger, MTU: o.MTU, Address: o.LocalAddress, AllowedAddress: o.AllowedIPs})
	if err != nil {
		return nil, err
	}
	bind := &peerBind{ctx: ctx, dialer: d, server: o.ServerOptions.Build()}
	dev := device.NewDevice(&stackTun{Device: stack, events: make(chan tun.Event)}, bind, device.NewLogger(device.LogLevelSilent, ""))
	return &client{Adapter: outbound.NewAdapterWithDialerOptions(Type, tag, []string{N.NetworkTCP, N.NetworkUDP}, o.DialerOptions), dns: service.FromContext[adapter.DNSRouter](ctx), stack: stack, device: dev, config: config}, nil
}

func (c *client) Start(stage adapter.StartStage) error {
	if stage != adapter.StartStatePostStart {
		return nil
	}
	err := c.device.IpcSet(c.config)
	c.config = ""
	if err != nil {
		return errors.New("AmneziaWG rejected profile parameters")
	}
	return c.device.Up()
}

func (c *client) Close() error { c.device.Close(); return nil }

func (c *client) DialContext(ctx context.Context, network string, dst M.Socksaddr) (net.Conn, error) {
	if !dst.IsFqdn() {
		return c.stack.DialContext(ctx, network, dst)
	}
	ips, err := c.dns.Lookup(ctx, dst.Fqdn, adapter.DNSQueryOptions{})
	if err != nil {
		return nil, err
	}
	return N.DialSerial(ctx, c.stack, network, dst, ips)
}

func (c *client) ListenPacket(ctx context.Context, dst M.Socksaddr) (net.PacketConn, error) {
	if !dst.IsFqdn() {
		return c.stack.ListenPacket(ctx, dst)
	}
	ips, err := c.dns.Lookup(ctx, dst.Fqdn, adapter.DNSQueryOptions{})
	if err != nil {
		return nil, err
	}
	pc, _, err := N.ListenSerial(ctx, c.stack, dst, ips)
	return pc, err
}

// The stack has no OS link events. Start brings the device up explicitly.
type stackTun struct {
	wireguard.Device
	events chan tun.Event
}

func (s *stackTun) Events() <-chan tun.Event { return s.events }
func (s *stackTun) Close() error             { close(s.events); return s.Device.Close() }

// sing-box's standard WireGuard bind rewrites reserved bytes, which would
// corrupt AmneziaWG headers. Use its dialer directly for datagrams instead.
type peerBind struct {
	ctx    context.Context
	dialer N.Dialer
	server M.Socksaddr
	mu     sync.Mutex
	socket net.Conn
}

func (b *peerBind) ParseEndpoint(s string) (conn.Endpoint, error) {
	return new(conn.StdNetBind).ParseEndpoint(s)
}
func (b *peerBind) Open(_ uint16) ([]conn.ReceiveFunc, uint16, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.socket != nil {
		return nil, 0, conn.ErrBindAlreadyOpen
	}
	socket, err := b.dialer.DialContext(b.ctx, N.NetworkUDP, b.server)
	if err != nil {
		return nil, 0, err
	}
	b.socket = socket
	ep, _ := b.ParseEndpoint("127.0.0.1:1")
	read := func(bufs [][]byte, sizes []int, eps []conn.Endpoint) (int, error) {
		n, err := socket.Read(bufs[0])
		if err != nil {
			return 0, err
		}
		sizes[0], eps[0] = n, ep
		return 1, nil
	}
	return []conn.ReceiveFunc{read}, 0, nil
}
func (b *peerBind) Close() error {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.socket == nil {
		return nil
	}
	err := b.socket.Close()
	b.socket = nil
	return err
}
func (b *peerBind) SetMark(uint32) error { return nil }
func (b *peerBind) BatchSize() int       { return 1 }
func (b *peerBind) Send(bufs [][]byte, _ conn.Endpoint) error {
	b.mu.Lock()
	socket := b.socket
	b.mu.Unlock()
	if socket == nil {
		return net.ErrClosed
	}
	for _, p := range bufs {
		if _, err := socket.Write(p); err != nil {
			return err
		}
	}
	return nil
}
