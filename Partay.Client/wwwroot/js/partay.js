// Small browser helpers called from Blazor through JS interop.
window.partay = {
    // Draws the join link as an SVG QR code inside the element. Uses qrcode-generator (MIT), in lib/qrcode.js.
    renderQr: function (elementId, text) {
        const el = document.getElementById(elementId);
        if (!el || typeof qrcode === "undefined") {
            return false;
        }
        const qr = qrcode(0, "M");
        qr.addData(text);
        qr.make();
        el.innerHTML = qr.createSvgTag({ cellSize: 6, margin: 0, scalable: true });
        return true;
    },

    // Opens the phone's share sheet, or copies the text when the browser has no share sheet.
    share: async function (title, text, url) {
        try {
            if (navigator.share) {
                await navigator.share({ title: title, text: text, url: url });
                return "shared";
            }
            await navigator.clipboard.writeText(text + " " + url);
            return "copied";
        } catch (e) {
            return e && e.name === "AbortError" ? "cancelled" : "failed";
        }
    }
};
