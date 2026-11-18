package bridge

import (
	"encoding/json"
	"slices"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

func (e *Engine) Snapshot() (string, error) {
	return onGoroutineErr(func() (string, error) {
		coreMu.Lock()
		defer coreMu.Unlock()
		if err := e.running(); err != nil {
			return "", err
		}
		groups := []any{}
		names := []string{}
		for name := range e.cfg.Proxies {
			names = append(names, name)
		}
		slices.Sort(names)
		for _, name := range names {
			p := e.cfg.Proxies[name]
			s, ok := p.Adapter().(*outboundgroup.Selector)
			if !ok {
				continue
			}
			items := []any{}
			for _, member := range s.Proxies() {
				items = append(items, map[string]any{"tag": member.Name(), "type": member.Type().String(), "delayMs": nil})
			}
			groups = append(groups, map[string]any{"tag": name, "type": "selector", "selected": s.Now(), "selectable": true, "items": items})
		}
		connections := []any{}
		statistic.DefaultManager.Range(func(t statistic.Tracker) bool {
			i := t.Info()
			m := i.Metadata
			connections = append(connections, map[string]any{"id": t.ID(), "network": m.NetWork.String(), "destination": m.RemoteAddress(), "domain": m.Host, "outbound": i.Chain.Last(), "chain": i.Chain, "uplinkTotal": i.UploadTotal.Load(), "downlinkTotal": i.DownloadTotal.Load(), "createdAtMs": i.Start.UnixMilli(), "closed": false})
			return true
		})
		up, down := statistic.DefaultManager.Now()
		totalUp, totalDown := statistic.DefaultManager.Total()
		b, err := json.Marshal(map[string]any{"groups": groups, "connections": connections, "status": map[string]any{"uplinkRate": up, "downlinkRate": down, "uplinkTotal": totalUp, "downlinkTotal": totalDown, "connectionsIn": len(connections), "connectionsOut": len(connections)}})
		return string(b), err
	})
}
