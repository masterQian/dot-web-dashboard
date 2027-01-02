(() => {
  const origin = "__DOT_ORIGIN__";
  if (window.top !== window || location.origin !== origin) return;
  for (const [name, channel] of [["DotNative", "storage"], ["DotFileNative", "files"]]) {
    const transport = {onmessage: null, postMessage(raw) {
      chrome.webview.postMessage(JSON.stringify({dotSdk: channel, request: JSON.parse(raw)}));
    }};
    chrome.webview.addEventListener("message", ({data}) => {
      if (data?.dotSdk === channel) transport.onmessage?.({data: JSON.stringify(data.reply)});
    });
    Object.defineProperty(globalThis, name, {value: transport});
  }
})();
