#!/usr/bin/env python3
"""
Generates the labeled 10-minute 3-speaker Hebrewpreter benchmark manifest
(100 Hebrew phrases including 10 preselected number/negation checks + 50 Russian
+ 50 English + 1 minute silence/room-noise specification).

Usage:
  python3 tools/benchmark/generate_benchmark_pack.py --manifest-only
"""
import argparse
import json
from pathlib import Path

NUMBER_NEGATION_HEBREW = [
    ("הרכבת יוצאת בשש וחצי בדיוק", "The train leaves at 6:30 sharp", "Поезд отправляется ровно в шесть тридцать"),
    ("הכרטיס עולה ארבעים וחמישה שקלים", "The ticket costs 45 shekels", "Билет стоит сорок пять шекелей"),
    ("אנחנו לא נוסעים היום לתל אביב", "We are not going to Tel Aviv today", "Мы сегодня не едем в Тель-Авив"),
    ("אל תשכח לקחת שלוש מפתחות", "Don't forget to take three keys", "Не забудь взять три ключа"),
    ("אין כאן אף אחד בשעה שמונה", "Nobody is here at eight o'clock", "Здесь никого нет в восемь часов"),
    ("הפגישה נדחתה משתיים לארבע", "The meeting moved from two to four", "Встречу перенесли с двух на четыре"),
    ("לא אמרתי מאה אלא מאתיים", "I didn't say one hundred, I said two hundred", "Я сказал не сто, а двести"),
    ("החנות סגורה ביום שבת לחלוטין", "The store is completely closed on Saturday", "Магазин полностью закрыт в субботу"),
    ("תביא שני בקבוקי מים ולא קפה", "Bring two bottles of water and not coffee", "Принеси две бутылки воды, а не кофе"),
    ("נשארו רק חמש עשרה דקות ליציאה", "Only fifteen minutes remain until departure", "До выхода осталось всего пятнадцать минут"),
]

EVERYDAY_HEBREW = [
    ("ניפגש בתחנה המרכזית ליד השער הראשי", "Let's meet at the central station by the main gate", "Встретимся на центральной станции у главного входа"),
    ("האוכל כאן ממש טעים ושקט נעים", "The food here is really tasty and pleasantly quiet", "Еда здесь очень вкусная и приятно тихо"),
    ("אפשר לקבל בבקשה את החשבון לשולחן", "Could we please get the bill for the table", "Можно, пожалуйста, счет к столу"),
    ("מחר בבוקר יש לנו פגישה חשובה במשרד", "Tomorrow morning we have an important meeting at the office", "Завтра утром у нас важная встреча в офисе"),
    ("איפה נמצאת הכניסה לחניון התת קרקעי", "Where is the entrance to the underground parking", "Где находится въезд в подземную парковку"),
    ("הדרך הביתה לוקחת בערך עשרים דקות", "The way home takes about twenty minutes", "Дорога домой занимает около двадцати минут"),
    ("תודה רבה על העזרה שלך היום", "Thank you very much for your help today", "Большое спасибо за твою помощь сегодня"),
    ("מתי האוטובוס הבא מגיע לרציף הזה", "When does the next bus arrive at this platform", "Когда следующий автобус придет на эту платформу"),
    ("אני חושב שכדאי שנצא מוקדם יותר", "I think we should leave earlier", "Я думаю, нам стоит выйти пораньше"),
    ("המזג אוויר היום הרבה יותר נעים מאתמול", "The weather today is much nicer than yesterday", "Погода сегодня намного приятнее, чем вчера"),
]

RUSSIAN_TURNS = [
    "Где вы сейчас находитесь?",
    "Позвони мне когда приедешь домой.",
    "Сегодня очень хорошая погода на улице.",
    "Давайте встретимся завтра утром в офисе.",
    "Сколько стоит билет до центра города?",
]

ENGLISH_TURNS = [
    "I'll call you back in five minutes.",
    "Let's grab coffee near the station.",
    "Did you check the train schedule yet?",
    "Please send me the updated address.",
    "We should leave before the traffic starts.",
]

SPEAKERS = ["speaker_a", "speaker_b", "speaker_c"]


def build_manifest() -> dict:
    turns = []
    t_ms = 1000
    he_idx = 0
    ru_idx = 0
    en_idx = 0

    for cycle in range(50):
        for _ in range(2):
            is_num_neg = he_idx < len(NUMBER_NEGATION_HEBREW)
            if is_num_neg:
                he, en_ref, ru_ref = NUMBER_NEGATION_HEBREW[he_idx]
            else:
                he, en_ref, ru_ref = EVERYDAY_HEBREW[(he_idx - len(NUMBER_NEGATION_HEBREW)) % len(EVERYDAY_HEBREW)]
            he_idx += 1
            turns.append({
                "id": f"he-{he_idx:03d}",
                "language": "he",
                "speaker": SPEAKERS[he_idx % 3],
                "isNumberOrNegationCheck": is_num_neg,
                "startMs": t_ms,
                "endMs": t_ms + 1700,
                "text": he,
                "referenceRu": ru_ref,
                "referenceEn": en_ref,
            })
            t_ms += 2800

        ru_idx += 1
        turns.append({
            "id": f"ru-{ru_idx:03d}",
            "language": "ru",
            "speaker": SPEAKERS[(ru_idx + 1) % 3],
            "isNumberOrNegationCheck": False,
            "startMs": t_ms,
            "endMs": t_ms + 1400,
            "text": RUSSIAN_TURNS[(ru_idx - 1) % len(RUSSIAN_TURNS)],
        })
        t_ms += 2600

        en_idx += 1
        turns.append({
            "id": f"en-{en_idx:03d}",
            "language": "en",
            "speaker": SPEAKERS[(en_idx + 2) % 3],
            "isNumberOrNegationCheck": False,
            "startMs": t_ms,
            "endMs": t_ms + 1400,
            "text": ENGLISH_TURNS[(en_idx - 1) % len(ENGLISH_TURNS)],
        })
        t_ms += 2600

    return {
        "name": "Hebrewpreter 10-Minute 3-Speaker Benchmark Manifest",
        "durationMs": t_ms + 60_000,
        "silenceTailMs": 60_000,
        "counts": {
            "hebrew": he_idx,
            "numberOrNegationChecks": len(NUMBER_NEGATION_HEBREW),
            "russian": ru_idx,
            "english": en_idx,
        },
        "turns": turns,
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", default="tools/benchmark/benchmark_manifest_10min.json")
    args = parser.parse_args()
    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    manifest = build_manifest()
    out_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"Wrote {out_path} ({len(manifest['turns'])} turns, duration {manifest['durationMs'] / 1000:.1f}s)")


if __name__ == "__main__":
    main()
