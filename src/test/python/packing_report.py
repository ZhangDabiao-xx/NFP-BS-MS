"""Locate the packing report for current runs and archived benchmark outputs."""


def packing_report_path(case_directory):
    report = case_directory / "report" / "run-report.json"
    if report.is_file():
        return report
    return case_directory / "llm" / "run-report.json"
