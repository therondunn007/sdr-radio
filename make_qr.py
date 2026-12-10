#!/usr/bin/env python3
"""Regenerate the Motion Watch QR code and share card for a release.

Usage: python3 make_qr.py <version>   (e.g. python3 make_qr.py 1.14)
Writes:
  ~/workspace/your_files/sdr-radio-qr-code.png
  ~/workspace/your_files/sdr-radio-share-card.png
Both encode the GitHub release download URL for that version.
"""
import sys

import qrcode
from PIL import Image, ImageDraw, ImageFont

VERSION = sys.argv[1] if len(sys.argv) > 1 else "1.0"
URL = f"https://github.com/therondunn007/sdr-radio/releases/download/v{VERSION}/sdr-radio.apk"
OUT_QR = "/home/hatch/workspace/your_files/sdr-radio-qr-code.png"
OUT_CARD = "/home/hatch/workspace/your_files/sdr-radio-share-card.png"

FONT_BOLD = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"
FONT_REG = "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"

BG = (7, 46, 42)          # dark teal
BORDER = (42, 157, 138)   # teal border
CIRCLE = (14, 74, 68)     # teal circle behind the QR
LIGHT = (230, 244, 240)   # near-white text
MUTED = (124, 192, 178)   # muted teal text


def make_qr_image(size: int) -> Image.Image:
    qr = qrcode.QRCode(error_correction=qrcode.constants.ERROR_CORRECT_M, box_size=20, border=2)
    qr.add_data(URL)
    qr.make(fit=True)
    img = qr.make_image(fill_color="black", back_color="white").convert("RGB")
    return img.resize((size, size), Image.NEAREST)


def centered(draw: ImageDraw.ImageDraw, cx: int, y: int, text: str, font: ImageFont.FreeTypeFont, fill):
    bbox = draw.textbbox((0, 0), text, font=font)
    w = bbox[2] - bbox[0]
    draw.text((cx - w / 2 - bbox[0], y), text, font=font, fill=fill)
    return y + (bbox[3] - bbox[1])


# Standalone QR code (white background).
qr_small = make_qr_image(600)
qr_small.save(OUT_QR)

# Share card, 1080 x 1350, same design as the earlier versions.
W, H = 1080, 1350
card = Image.new("RGB", (W, H), BG)
d = ImageDraw.Draw(card)

# Rounded border.
d.rounded_rectangle([45, 45, W - 45, H - 45], radius=55, outline=BORDER, width=4)

# Teal circle behind the QR.
d.ellipse([W // 2 - 400, 560, W // 2 + 400, 1360], fill=CIRCLE)

# Title and subtitle.
title_font = ImageFont.truetype(FONT_BOLD, 105)
sub_font = ImageFont.truetype(FONT_REG, 47)
y = 165
y = centered(d, W // 2, y, "SDR RADIO", title_font, LIGHT)
y += 28
y = centered(d, W // 2, y, "Software defined radio receiver", sub_font, MUTED)
y += 8
centered(d, W // 2, y, "Airband - FM - ADS-B radar", sub_font, MUTED)

# QR code.
qr_big = make_qr_image(640)
card.paste(qr_big, (W // 2 - 320, 430))

# Footer.
foot_font = ImageFont.truetype(FONT_REG, 45)
small_font = ImageFont.truetype(FONT_REG, 35)
centered(d, W // 2, 1115, "Scan to download", foot_font, LIGHT)
centered(d, W // 2, 1185, "github.com/therondunn007/sdr-radio", small_font, MUTED)

card.save(OUT_CARD)
print(f"wrote {OUT_QR}")
print(f"wrote {OUT_CARD}")
print(f"url: {URL}")
