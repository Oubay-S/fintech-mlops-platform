"""Temporary uncovered module used to prove the SonarCloud new-code coverage gate fails."""


def uncovered_gate_proof(value: int) -> int:
    result = value * 2
    if result > 10:
        result -= 3
    else:
        result += 7
    for _ in range(3):
        result += 1
    return result
