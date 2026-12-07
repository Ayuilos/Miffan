package main

import (
	"encoding/binary"
	"io"
	"os"
	"sync"
	"time"
)

// asyncStreamPipeBytes is the buffer between the connector's writers and the QUIC stream: enough for a
// few 64 KiB frames, so a writer does not wait for each frame to be taken off the wire.
const asyncStreamPipeBytes = 256 << 10

// asyncStreamPipe is a bounded in-memory pipe, like io.Pipe but buffered: a write returns as soon as
// its bytes are in the buffer, and one read takes everything that is there, so several frames written
// together leave in one QUIC write. A write that finds the buffer full waits for the reader.
//
//   - Close (the write side) lets the reader drain what is buffered, then ends it with io.EOF.
//   - CloseWithError fails both sides at once, dropping what is buffered (as a failed io.Pipe would).
//   - readerCloser().Close() is the read side going away: writes then fail with io.ErrClosedPipe.
type asyncStreamPipe struct {
	mu         sync.Mutex
	cond       *sync.Cond
	buf        []byte
	head, size int
	closed     bool  // write side closed
	readClosed bool  // read side closed
	failure    error // set by CloseWithError
}

func newAsyncStreamPipe(capacity int) *asyncStreamPipe {
	p := &asyncStreamPipe{buf: make([]byte, capacity)}
	p.cond = sync.NewCond(&p.mu)
	return p
}

type asyncPipeReadCloser struct{ p *asyncStreamPipe }

func (r asyncPipeReadCloser) Read(b []byte) (int, error) { return r.p.Read(b) }
func (r asyncPipeReadCloser) Close() error {
	r.p.mu.Lock()
	r.p.readClosed = true
	r.p.cond.Broadcast()
	r.p.mu.Unlock()
	return nil
}

// readerCloser is the read side's Close.
func (p *asyncStreamPipe) readerCloser() io.Closer { return asyncPipeReadCloser{p} }

func (p *asyncStreamPipe) Read(b []byte) (int, error) {
	if len(b) == 0 {
		return 0, nil
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	for {
		if p.failure != nil {
			return 0, p.failure
		}
		if p.readClosed {
			return 0, io.ErrClosedPipe
		}
		if p.size > 0 {
			break
		}
		if p.closed {
			return 0, io.EOF
		}
		p.cond.Wait()
	}
	n := 0
	for n < len(b) && p.size > 0 {
		chunk := min(len(b)-n, p.size, len(p.buf)-p.head)
		copy(b[n:], p.buf[p.head:p.head+chunk])
		p.head = (p.head + chunk) % len(p.buf)
		p.size -= chunk
		n += chunk
	}
	p.cond.Broadcast()
	return n, nil
}

func (p *asyncStreamPipe) Write(b []byte) (int, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.writeLocked(b, nil)
}

// WriteFrame writes one stream frame (type, 4-byte length, payload) without building it first.
// deadlineNano is a unix time in nanoseconds, or 0 for none; a write still waiting for room at the
// deadline fails the pipe with os.ErrDeadlineExceeded, as the unbuffered pipe did.
func (p *asyncStreamPipe) WriteFrame(typ byte, payload []byte, deadlineNano int64) error {
	var hdr [5]byte
	hdr[0] = typ
	binary.BigEndian.PutUint32(hdr[1:], uint32(len(payload)))
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.failure != nil {
		return p.failure
	}
	if p.closed || p.readClosed {
		return io.ErrClosedPipe
	}
	if deadlineNano > 0 && time.Until(time.Unix(0, deadlineNano)) <= 0 {
		p.failLocked(os.ErrDeadlineExceeded)
		return os.ErrDeadlineExceeded
	}
	var expired bool
	var timer *time.Timer
	if deadlineNano > 0 {
		// Only started when the buffer cannot take the frame at once.
		defer func() {
			if timer != nil {
				timer.Stop()
			}
		}()
	}
	wait := func() error {
		if deadlineNano > 0 && timer == nil {
			d := time.Until(time.Unix(0, deadlineNano))
			if d <= 0 {
				expired = true
			} else {
				timer = time.AfterFunc(d, func() {
					p.mu.Lock()
					expired = true
					p.cond.Broadcast()
					p.mu.Unlock()
				})
			}
		}
		if expired {
			p.failLocked(os.ErrDeadlineExceeded)
			return os.ErrDeadlineExceeded
		}
		p.cond.Wait()
		if expired {
			p.failLocked(os.ErrDeadlineExceeded)
			return os.ErrDeadlineExceeded
		}
		return nil
	}
	nHdr, err := p.writeLocked(hdr[:], wait)
	if err != nil {
		if nHdr > 0 {
			p.failLocked(err)
		}
		return err
	}
	if _, err := p.writeLocked(payload, wait); err != nil {
		// Header was already buffered; poison the pipe so the peer never sees a truncated frame + EOF.
		p.failLocked(err)
		return err
	}
	return nil
}

// writeLocked copies b into the buffer, calling wait (or waiting without a limit) while it is full.
func (p *asyncStreamPipe) writeLocked(b []byte, wait func() error) (int, error) {
	written := 0
	for len(b) > 0 {
		if p.failure != nil {
			return written, p.failure
		}
		if p.closed || p.readClosed {
			return written, io.ErrClosedPipe
		}
		free := len(p.buf) - p.size
		if free == 0 {
			if wait != nil {
				if err := wait(); err != nil {
					return written, err
				}
			} else {
				p.cond.Wait()
			}
			continue
		}
		n := min(len(b), free)
		for done := 0; done < n; {
			tail := (p.head + p.size) % len(p.buf)
			chunk := min(n-done, len(p.buf)-tail)
			copy(p.buf[tail:tail+chunk], b[done:done+chunk])
			p.size += chunk
			done += chunk
		}
		written += n
		b = b[n:]
		p.cond.Broadcast()
	}
	if p.failure != nil {
		return written, p.failure
	}
	return written, nil
}

func (p *asyncStreamPipe) failLocked(err error) {
	if p.failure == nil {
		p.failure = err
	}
	p.head, p.size = 0, 0
	p.cond.Broadcast()
}

// Close ends the write side: the reader gets what is buffered, then io.EOF.
func (p *asyncStreamPipe) Close() error {
	p.mu.Lock()
	p.closed = true
	p.cond.Broadcast()
	p.mu.Unlock()
	return nil
}

// CloseWithError fails both sides at once; buffered bytes are dropped.
func (p *asyncStreamPipe) CloseWithError(err error) error {
	if err == nil {
		err = io.ErrClosedPipe
	}
	p.mu.Lock()
	p.failLocked(err)
	p.mu.Unlock()
	return nil
}
