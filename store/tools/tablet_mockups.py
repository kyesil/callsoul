"""
Play Store tablet screenshots: each landscape tablet capture in graphics/raw/<lang>/tab-*.png goes
into a slim tablet frame on the same glass grey as the phone shots, under a one-line caption.
16:9 at 1920x1080, which the store takes for both 7- and 10-inch tablets.

    python store/tools/tablet_mockups.py
"""
import os

from PIL import Image, ImageDraw, ImageFilter, ImageFont

from mockups import BOLD, INK, RAW, SHOTS, glass_background, rounded

W, H = 1920, 1080

CAPTIONS = {
    "tr": {
        "tab-2-contacts": "Rehber, ekranın ortasında rahatça",
        "tab-3-profile": "Kişi sayfası, arama geçmişiyle",
        "tab-4-incoming": "Gelen arama, yatay ekranda da",
        "tab-5-talk": "Konuşurken her şey tek dokunuşta",
    },
    "en": {
        "tab-2-contacts": "Your contacts, centred and easy to read",
        "tab-3-profile": "A contact's page, with call history",
        "tab-4-incoming": "Incoming calls, in landscape too",
        "tab-5-talk": "Everything one tap away in a call",
    },
}


def tablet(screen, height):
    """The capture inside a slim graphite frame, with a soft shadow, as RGBA."""
    bezel, radius = 22, 46
    sh = height - 2 * bezel
    sw = round(screen.width * sh / screen.height)
    screen = screen.convert("RGB").resize((sw, sh), Image.LANCZOS)
    fw, fh = sw + 2 * bezel, sh + 2 * bezel
    pad = 70
    out = Image.new("RGBA", (fw + 2 * pad, fh + 2 * pad), (0, 0, 0, 0))
    shadow = Image.new("RGBA", out.size, (0, 0, 0, 0))
    ImageDraw.Draw(shadow).rounded_rectangle((pad, pad + 18, pad + fw, pad + fh + 18), radius=radius, fill=(20, 26, 34, 90))
    out = Image.alpha_composite(out, shadow.filter(ImageFilter.GaussianBlur(22)))
    frame = Image.new("RGBA", (fw, fh), (21, 24, 28, 255))
    frame.paste(screen, (bezel, bezel), rounded((sw, sh), radius - bezel))
    ImageDraw.Draw(frame).rounded_rectangle((1, 1, fw - 2, fh - 2), radius=radius, outline=(120, 128, 138, 255), width=2)
    out.paste(frame, (pad, pad), rounded((fw, fh), radius))
    return out, pad


def main():
    font = ImageFont.truetype(BOLD, 54)
    for lang, captions in CAPTIONS.items():
        out_dir = os.path.join(SHOTS, lang, "tablet")
        os.makedirs(out_dir, exist_ok=True)
        for name, caption in captions.items():
            canvas = glass_background(W, H).convert("RGBA")
            ImageDraw.Draw(canvas).text((W / 2, 62), caption, font=font, fill=INK, anchor="ma")
            framed, pad = tablet(Image.open(os.path.join(RAW, lang, name + ".png")), 860)
            canvas.alpha_composite(framed, ((W - framed.width) // 2, 170 - pad))
            canvas.convert("RGB").save(os.path.join(out_dir, name + ".png"))
    print("ok")


if __name__ == "__main__":
    main()
