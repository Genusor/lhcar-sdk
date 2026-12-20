// Package mobile exposes a gomobile-compatible facade without HTTP or UI.
package mobile

import (
	"encoding/json"
	"github.com/Genusor/lhcar-sdk/core"
)

type Session struct{ c *core.Client }

func NewSession() *Session                         { return &Session{core.New()} }
func (s *Session) Start(host, source string) error { return s.c.Start(host, source) }
func (s *Session) Stop()                           { s.c.Stop() }
func (s *Session) Arm(on bool)                     { s.c.Arm(on) }
func (s *Session) Drive(direction string)          { s.c.Drive(direction) }
func (s *Session) JPEG() []byte                    { f, _ := s.c.Snapshot(); return f }
func (s *Session) StatsJSON() string {
	v := s.c.Statistics()
	b, _ := json.Marshal(v)
	return string(b)
}

func (s *Session) DriveAxes(steering, throttle float64) { s.c.DriveAxes(steering, throttle) }

func (s *Session) StartVideoOnly(host, source string) error { return s.c.StartVideoOnly(host, source) }

func (s *Session) StartOnNetwork(host, source string, videoOnly bool, handle int64) error {
	return s.c.StartOnNetwork(host, source, videoOnly, handle)
}

// SetSpeedMode selects slow (false) or fast (true); changing mode disarms.
func (s *Session) SetSpeedMode(fast bool) { s.c.SetSpeedMode(fast) }
