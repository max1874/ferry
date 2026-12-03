// Command ferry-export saves one snapshot of a private Ferry timeline.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"
)

func main() {
	flags := flag.NewFlagSet("ferry-export", flag.ContinueOnError)
	server := flags.String("server", "", "private HTTP(S) Ferry origin")
	dest := flags.String("dest", "", "parent folder for Ferry-<archive_id>")
	flags.Usage = func() {
		fmt.Fprintln(os.Stderr, "Usage: ferry-export -server http://127.0.0.1:42817 -dest PATH\nJoins as Ferry Export. If needed, supply FERRY_ACCESS_PASSWORD through the environment.\nAlternatively set FERRY_DEVICE_TOKEN to skip joining and token storage. Use HTTP only on a trusted LAN.")
	}
	// Don't echo unrecognized arguments (they could be credentials).
	flags.SetOutput(io.Discard)
	if err := flags.Parse(os.Args[1:]); errors.Is(err, flag.ErrHelp) {
		return
	} else if err != nil || flags.NArg() != 0 || *server == "" || *dest == "" {
		flags.Usage()
		os.Exit(2)
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if err := run(ctx, *server, *dest, os.Stderr); err != nil {
		fmt.Fprintln(os.Stderr, "ferry-export:", err)
		os.Exit(1)
	}
}

func run(ctx context.Context, server, dest string, progress io.Writer) error {
	api, err := newAPI(server)
	if err != nil {
		return err
	}
	defer api.client.CloseIdleConnections()
	if dest == "" {
		return errors.New("destination required")
	}
	if err := os.MkdirAll(dest, 0700); err != nil {
		return err
	}
	dest, err = realDir(dest)
	if err != nil {
		return err
	}
	api.token, err = api.deviceToken(ctx, dest)
	if err != nil {
		return err
	}
	return api.export(ctx, dest, progress)
}

func realDir(path string) (string, error) {
	p, err := filepath.Abs(path)
	if err != nil {
		return "", err
	}
	return filepath.EvalSymlinks(p)
}
