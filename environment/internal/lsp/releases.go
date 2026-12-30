package lsp

// Pinned from fengwk/kk-lsp release manifests, SHA256SUMS and GitHub asset digests.
// Never consult a remote manifest when installing.
func releaseAssets(id string) map[platform]asset {
	switch id {
	case "clangd":
		return pinnedAssets(id, asset{Version: "22.1.6", Entry: "bin/clangd", Args: []string{"--background-index", "--enable-config=false"}}, map[platform]string{
			{"linux", "amd64"}:   "2b552a184baf3cd73abf0d1013f10bbb33663493807f6826cbf2a1f1c2ad36c0",
			{"darwin", "amd64"}:  "e3cf6df9dc6243daf7654fc7838036561cd8e52a42f2a601005c7d5e60103a5d",
			{"darwin", "arm64"}:  "e3cf6df9dc6243daf7654fc7838036561cd8e52a42f2a601005c7d5e60103a5d",
			{"windows", "amd64"}: "a620dfd1e875cf871f2fe58822e607a99b003210ef22cd96f6b6f8be7d8e59a8",
		})
	case "gopls":
		return pinnedAssets(id, asset{Version: "0.22.0", Entry: "bin/gopls", Args: []string{"serve"}}, map[platform]string{
			{"linux", "amd64"}:   "4f45bab416d712dee8110090bafe088453e22b339a6aa39fbe8d406af6ecf9fb",
			{"linux", "arm64"}:   "626f1c7cbd9e3196b4d361268c84898a420d9b2c5ec7533e4f2daab692c4afb7",
			{"darwin", "amd64"}:  "cd5c1351eb6c97f57d663785c917d96fa33078c5c2d2cde31f4a09c81df2e2c7",
			{"darwin", "arm64"}:  "324073def02f14a516c3256c571fe1d78c4bdf8d2b85d559a4171dbe9be0490d",
			{"windows", "amd64"}: "cfca82fe38ad75e24db3940b37c02033946d103ebbbab6dbeb8902a42156a7cd",
		})
	case "pyright":
		return pinnedAssets(id, asset{Version: "1.1.407", Entry: "node_modules/pyright/langserver.index.js", Runtime: "kk-node", Args: []string{"--stdio"}}, map[platform]string{
			{"linux", "amd64"}:   "22b02458322cf7656214f242e2515e5b56032105f37355821b00cb1e68586ee0",
			{"linux", "arm64"}:   "22b02458322cf7656214f242e2515e5b56032105f37355821b00cb1e68586ee0",
			{"darwin", "amd64"}:  "442b2996d08cc2e2aa73ddc18a84edd771d0c4b6764a7f38a87e1cef4f20eda4",
			{"darwin", "arm64"}:  "442b2996d08cc2e2aa73ddc18a84edd771d0c4b6764a7f38a87e1cef4f20eda4",
			{"windows", "amd64"}: "b22f03bccef05023369bea55460eb723c92694cf3db08e0273221c92865e7fbc",
		})
	case "typescript-language-server":
		return pinnedAssets(id, asset{
			Version: "4.3.4", Entry: "node_modules/typescript-language-server/lib/cli.mjs", Runtime: "kk-node",
			Args: []string{"--stdio"}, TSServerPath: "node_modules/typescript/lib/tsserver.js",
		}, map[platform]string{
			{"linux", "amd64"}:   "392267fcc79379f75d091052f6b34d4824d111c6835848a3f448f359b984c575",
			{"linux", "arm64"}:   "392267fcc79379f75d091052f6b34d4824d111c6835848a3f448f359b984c575",
			{"darwin", "amd64"}:  "bba44502e46d4eee850634938a76d3ec36e5684afe6d11f405c58fa31f3b4849",
			{"darwin", "arm64"}:  "bba44502e46d4eee850634938a76d3ec36e5684afe6d11f405c58fa31f3b4849",
			{"windows", "amd64"}: "d7d3a540921fa16e3fd67da1f95b2ce2f6bc6b7a51989f906e77e7f38c36c3c9",
		})
	default:
		return nil
	}
}

func pinnedAssets(id string, launch asset, digests map[platform]string) map[platform]asset {
	assets := make(map[platform]asset, len(digests))
	for target, digest := range digests {
		a, osName := launch, target.os
		a.Format = "tar.gz"
		switch osName {
		case "darwin":
			osName = "macos"
		case "windows":
			a.Format = "zip"
			if a.Runtime == "" {
				a.Entry += ".exe"
			}
		}
		a.URL = "https://github.com/fengwk/kk-lsp/releases/download/" + id + "-v" + a.Version + "-kk.1/" + id + "-" + osName + "-" + target.arch + "." + a.Format
		a.SHA256 = digest
		assets[target] = a
	}
	return assets
}
