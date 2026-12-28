//go:build with_gvisor

// Kelevra (core-xhttp/apply.py, правка 10): взаимный замок «Дома» с паузой сети.
//
// Настоящий Endpoint (WireGuard поверх detour, стек gVisor), detour при пропавшей
// сети отвечает ошибкой — как на телефоне. В туннель идёт трафик, сеть пропадает,
// ядру говорят NetworkPause() и потом NetworkWake() — с того же потока, как это
// делает главный поток приложения. На v1.14.1 без правки NetworkPause не
// возвращается никогда (ANR 25–27.12.2026).
package wireguard

import (
	"context"
	"encoding/base64"
	"errors"
	"net"
	"net/netip"
	"runtime"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/pause"
)

type setDialer struct {
	fakeDialer
	propala atomic.Bool
}

func (d *setDialer) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	if d.propala.Load() {
		// набор был в пути, когда сеть пропала: ошибка приходит не сразу. Ровно в этом
		// промежутке NetworkPause и встаёт в круг с отправителем.
		select {
		case <-ctx.Done():
		case <-time.After(400 * time.Millisecond):
		}
		return nil, errors.New("no available network interface")
	}
	return d.fakeDialer.DialContext(ctx, network, destination)
}

func (d *setDialer) rvatVse() {
	d.mu.Lock()
	defer d.mu.Unlock()
	for _, l := range d.links {
		l.Close()
	}
}

// zhdatOtpravitelya ждёт, пока отправитель WireGuard войдёт в набор detour: на телефоне
// по «Дому» всё время идёт трафик, и он там почти всегда, а здесь пир молчит и шлёт
// только рукопожатия раз в 5 с — ловим этот миг.
func zhdatOtpravitelya(t *testing.T) {
	buf := make([]byte, 1<<20)
	srok := time.Now().Add(20 * time.Second)
	for time.Now().Before(srok) {
		for _, g := range strings.Split(string(buf[:runtime.Stack(buf, true)]), "\n\n") {
			if strings.Contains(g, "(*ClientBind).Send") && strings.Contains(g, "(*setDialer).DialContext") {
				return
			}
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatal("отправитель за 20 с ни разу не набирал detour")
}

func kelevraKlyuch(b byte) string {
	k := make([]byte, 32)
	for i := range k {
		k[i] = b + byte(i)
	}
	k[0] &= 248
	k[31] = (k[31] & 127) | 64
	return base64.StdEncoding.EncodeToString(k)
}

func TestKelevraPropazhaSetiNeVeshaet(t *testing.T) {
	ctx, cancel := context.WithCancel(pause.WithDefaultManager(context.Background()))
	defer cancel()
	manager := service.FromContext[pause.Manager](ctx)
	d := &setDialer{fakeDialer: fakeDialer{aliveFrom: -1}}
	e, err := NewEndpoint(EndpointOptions{
		Context:    ctx,
		Logger:     logger.NOP(),
		Dialer:     d,
		MTU:        1280,
		Address:    []netip.Prefix{netip.MustParsePrefix("10.9.9.2/32")},
		PrivateKey: kelevraKlyuch(1),
		UDPTimeout: time.Minute,
		Peers: []PeerOptions{{
			Endpoint:                    M.ParseSocksaddr("192.0.2.1:51820"),
			PublicKey:                   kelevraKlyuch(77),
			AllowedIPs:                  []netip.Prefix{netip.MustParsePrefix("0.0.0.0/0")},
			PersistentKeepaliveInterval: 25,
		}},
	})
	if err != nil {
		t.Fatal(err)
	}
	if err = e.Start(false); err != nil {
		t.Fatal(err)
	}
	if err = e.Start(true); err != nil {
		t.Fatal(err)
	}

	stop := make(chan struct{})
	defer close(stop)
	go func() { // приложения шлют в «Дом» без остановки
		for {
			select {
			case <-stop:
				return
			case <-time.After(20 * time.Millisecond):
			}
			c, cancel := context.WithTimeout(ctx, 200*time.Millisecond)
			if conn, dialErr := e.DialContext(c, "tcp", M.ParseSocksaddr("10.9.9.1:443")); dialErr == nil {
				conn.Close()
			}
			cancel()
		}
	}()
	time.Sleep(time.Second)
	if d.count() == 0 {
		t.Fatal("detour ни разу не позвали — тест ничего не проверяет")
	}

	for krug := 1; krug <= 2; krug++ {
		// сеть пропала: линия рвётся сразу, а Android говорит об этом чуть позже
		d.propala.Store(true)
		d.rvatVse()
		zhdatOtpravitelya(t)
		bylo := d.count()
		gotovo := make(chan time.Duration, 1)
		go func() { // «главный поток»
			nachalo := time.Now()
			manager.NetworkPause()
			manager.NetworkPause()
			gotovo <- time.Since(nachalo)
			time.Sleep(200 * time.Millisecond)
			d.propala.Store(false)
			manager.NetworkWake()
			gotovo <- time.Since(nachalo)
		}()
		for _, shag := range []string{"сеть пропала", "сеть вернулась"} {
			select {
			case za := <-gotovo:
				t.Logf("круг %d, «%s»: %v", krug, shag, za)
				if shag == "сеть пропала" && za > 100*time.Millisecond {
					t.Errorf("«%s» держит главный поток %v", shag, za)
				}
			case <-time.After(15 * time.Second):
				t.Fatalf("круг %d: «%s» не вернулась за 15 с — замок", krug, shag)
			}
		}
		// и «Дом» после возврата сети снова набирает detour
		srok := time.Now().Add(15 * time.Second)
		for d.count() == bylo {
			if time.Now().After(srok) {
				t.Fatalf("круг %d: после возврата сети detour не набран за 15 с", krug)
			}
			time.Sleep(50 * time.Millisecond)
		}
	}
	zakryt := make(chan struct{})
	go func() { e.Close(); close(zakryt) }()
	select {
	case <-zakryt:
	case <-time.After(15 * time.Second):
		t.Fatal("Close не вернулся за 15 с")
	}
}
