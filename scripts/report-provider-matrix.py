from collections import Counter
from pathlib import Path
import re
import sys
from xml.etree import ElementTree


CASES = {
    "bufferedWithoutSchema": "Обычный / текст",
    "bufferedWithSchema": "Обычный / JSON Schema",
    "streamingWithoutSchema": "Поток / текст",
    "mcpBufferedWithoutSchema": "MCP с результатом",
    "applicationToolRoundTrip": "Внешний инструмент с результатом",
    "image": "Изображение",
}


def summarize(case):
    failed = case.find("failure")
    if failed is None:
        failed = case.find("error")
    if failed is not None:
        message = failed.get("message", "").split("\n", 1)[0]
        reason = message.partition(": ")[2] or message
        stats = re.search(r"POST=\d+ reserved_micro_usd=\d+", case.findtext("system-out") or "")
        return "FAIL", f"{reason} | {stats.group()}" if stats else reason
    if case.find("skipped") is not None:
        reason = (case.findtext("system-out") or "").strip()
        if "не поддерживается" in reason:
            return "не поддерживается", ""
        return "не проверено", reason.removeprefix("не проверено: ")
    return "PASS", (case.findtext("system-out") or "").strip()


def read_results(directory):
    results = {}
    for report in sorted(directory.glob("TEST-*.xml")):
        for case in ElementTree.parse(report).getroot().iter("testcase"):
            match = re.fullmatch(r"([^\[]+)\[([^\]]+)\](?:\[jvm\])?", case.get("name", ""))
            if match:
                method, label = match.groups()
                provider, separator, model = label.partition("/")
                if method in CASES and separator and (provider == "BFL") == (method == "image"):
                    results[provider, model, method] = summarize(case)
    return results


def print_table(results):
    rows = [["Провайдер", "Модель", "Режим", "Статус", "Результат"]]
    totals = Counter()
    for provider, model in dict.fromkeys((provider, model) for provider, model, _ in results):
        for method, title in CASES.items():
            if (provider, model, method) not in results:
                continue
            status, result = results[provider, model, method]
            totals[status] += 1
            result = " ".join(result.split())
            if len(result) > 80:
                result = result[:79] + "…"
            rows.append([provider, model, title, status, result or "—"])

    widths = [max(map(len, column)) for column in zip(*rows)]
    print("\nИтог тестов")
    for index, row in enumerate(rows):
        print(" | ".join(value.ljust(width) for value, width in zip(row, widths)).rstrip())
        if index == 0:
            print("-+-".join("-" * width for width in widths))
    print(
        f"\nВсего {sum(totals.values())} — PASS {totals['PASS']}, FAIL {totals['FAIL']}, "
        f"не проверено {totals['не проверено']}, не поддерживается {totals['не поддерживается']}",
    )


if __name__ == "__main__":
    results = read_results(Path(sys.argv[1]))
    print_table(results)
    sys.exit(0 if results else 1)
