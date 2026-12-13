"""Genere ual-tuya/guide-tuya.gif : les etapes de la creation du compte Tuya
jusqu'a la cle locale dans l'app. Chaque diapositive reste 2,4 s."""

from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

WIDTH, HEIGHT = 960, 540
BG = (18, 20, 26)
PANEL = (30, 34, 44)
ACCENT = (255, 138, 0)
ACCENT2 = (92, 200, 255)
TEXT = (238, 240, 245)
DIM = (150, 156, 170)
GREEN = (90, 210, 120)


def font(size, bold=False):
    candidates = [
        "C:/Windows/Fonts/segoeuib.ttf" if bold else "C:/Windows/Fonts/segoeui.ttf",
        "C:/Windows/Fonts/arialbd.ttf" if bold else "C:/Windows/Fonts/arial.ttf",
    ]
    for path in candidates:
        if Path(path).exists():
            return ImageFont.truetype(path, size)
    return ImageFont.load_default()


SLIDES = [
    {
        "step": "0",
        "title": "Obtenir la clé locale Tuya",
        "lines": [
            "De la création du compte jusqu'à la lampe dans",
            "l'app Universal Ambient Light.",
            "",
            "La clé ne quitte jamais l'appareil : elle est",
            "lue une fois sur votre compte Tuya, puis tout",
            "fonctionne en local.",
        ],
        "footer": "Guide Sync Box Tuya",
    },
    {
        "step": "1",
        "title": "Créer le compte développeur",
        "lines": [
            "Sur un ordinateur ou un téléphone :",
            "iot.tuya.com",
            "",
            "Inscrivez-vous (gratuit), puis",
            "Cloud → Cloud Development →",
            "créez un projet (Data Center = votre région :",
            "eu, us, cn, in ou sg).",
        ],
        "footer": "iot.tuya.com",
    },
    {
        "step": "2",
        "title": "Lier votre compte Smart Life",
        "lines": [
            "Dans le projet : onglet « Devices » →",
            "Link App Account → Add App Account",
            "",
            "Un QR code s'affiche : scannez-le avec",
            "l'app Tuya / Smart Life",
            "(onglet « Moi » → icône scan).",
            "",
            "Tous vos appareils apparaissent dans le projet.",
        ],
        "footer": "Smart Life → Moi → scan du QR",
    },
    {
        "step": "3",
        "title": "Copier les identifiants du projet",
        "lines": [
            "Vue d'ensemble du projet : vous y trouvez",
            "",
            "• Access ID",
            "• Access Secret",
            "",
            "C'est ce que l'app vous demandera.",
            "Gardez-les pour vous : ils donnent accès",
            "à votre liste d'appareils.",
        ],
        "footer": "Project → Overview",
    },
    {
        "step": "4",
        "title": "Dans l'app : récupérer les appareils",
        "lines": [
            "Réglages → Connexion → Lampes et zones →",
            "« Ajouter une lampe Tuya »",
            "",
            "Collez Access ID, Access Secret et la région,",
            "puis appuyez sur « Récupérer mes appareils ».",
            "",
            "La liste de vos appareils s'affiche avec",
            "leurs noms.",
        ],
        "footer": "Universal Ambient Light",
    },
    {
        "step": "5",
        "title": "Choisir la lampe et sa version",
        "lines": [
            "Sélectionnez l'appareil dans la liste,",
            "puis renseignez :",
            "",
            "• l'adresse IP (bouton « Chercher sur le réseau »",
            "  ou saisie à la main)",
            "• la version : 3.3, 3.4 ou 3.5",
            "",
            "Appuyez sur « Ajouter ».",
        ],
        "footer": "ip|deviceId|localKey|version|segments",
    },
    {
        "step": "6",
        "title": "C'est prêt",
        "lines": [
            "La lampe est ajoutée à sa zone.",
            "Lancez l'éclairage : la bande suit l'écran",
            "zone par zone - gauche, haut, droite.",
            "",
            "Le cloud Tuya n'est plus utilisé :",
            "tout reste sur votre réseau.",
        ],
        "footer": "Bon film !",
    },
]


def draw_slide(slide, progress):
    image = Image.new("RGB", (WIDTH, HEIGHT), BG)
    draw = ImageDraw.Draw(image)
    # panneau
    draw.rounded_rectangle([40, 40, WIDTH - 40, HEIGHT - 40], 24, fill=PANEL)
    # barre de progression
    bar_y = HEIGHT - 74
    draw.rounded_rectangle([80, bar_y, WIDTH - 80, bar_y + 8], 4, fill=(45, 50, 62))
    right = 80 + (WIDTH - 160) * progress
    draw.rounded_rectangle([80, bar_y, right, bar_y + 8], 4, fill=ACCENT)
    # pastille d'etape
    step = slide["step"]
    if step != "0":
        draw.ellipse([80, 74, 142, 136], outline=ACCENT, width=4)
        step_font = font(30, bold=True)
        box = draw.textbbox((0, 0), step, font=step_font)
        draw.text(
            (111 - (box[2] - box[0]) / 2, 105 - (box[3] - box[1]) / 2 - box[1]),
            step, font=step_font, fill=ACCENT,
        )
    # titre
    title_x = 170 if step != "0" else 84
    draw.text((title_x, 82), slide["title"], font=font(36, bold=True), fill=TEXT)
    # lignes
    y = 170
    for line in slide["lines"]:
        color = TEXT
        if line.startswith("•"):
            color = ACCENT2
        elif "iot.tuya.com" in line or "ip|deviceId" in line:
            color = GREEN
        draw.text((84, y), line, font=font(24), fill=color)
        y += 38
    # pied
    draw.text((84, HEIGHT - 118), slide["footer"], font=font(20), fill=DIM)
    return image


frames = []
durations = []
for index, slide in enumerate(SLIDES):
    progress = (index + 1) / len(SLIDES)
    image = draw_slide(slide, progress)
    frames.append(image)
    durations.append(2400)
    # fondu vers la diapositive suivante
    if index + 1 < len(SLIDES):
        following = draw_slide(SLIDES[index + 1], (index + 2) / len(SLIDES))
        for step in range(1, 5):
            frames.append(Image.blend(image, following, step / 5))
            durations.append(90)

# verification : aucune ligne ne doit depasser du panneau
draw = ImageDraw.Draw(frames[0])
measure_font = font(24)
for slide in SLIDES:
    for line in slide["lines"]:
        width = draw.textlength(line, font=measure_font)
        if width > WIDTH - 170:
            print(f"trop long ({width:.0f} px) : {line}")

out = Path(r"C:\Users\mathieu\AppData\Roaming\Kodi\addons\plugin.video.m6direct\ual-tuya\guide-tuya.gif")
frames[0].save(
    out,
    save_all=True,
    append_images=frames[1:],
    duration=durations,
    loop=0,
    optimize=True,
)
print(f"GIF ecrit : {out} ({out.stat().st_size // 1024} Ko, {len(frames)} images)")
