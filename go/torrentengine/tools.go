//go:build tools

package torrentengine

// Keeps golang.org/x/mobile in go.mod: `gomobile bind` needs its bind package.
import _ "golang.org/x/mobile/bind"
