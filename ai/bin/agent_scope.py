"""Path matching shared by the permission gate and task scope reports."""

import re


def within(path: str, root: str) -> bool:
    norm_path = path.rstrip("/") + "/"
    norm_root = root.rstrip("/") + "/"
    return norm_path.startswith(norm_root) and "/../" not in norm_path


def glob_match(text: str, pattern: str) -> bool:
    i, n = 0, len(pattern)
    parts = []
    while i < n:
        c = pattern[i]
        if c == "*":
            if i + 1 < n and pattern[i + 1] == "*":
                if i + 2 < n and pattern[i + 2] == "/":
                    parts.append("(.*/)?")
                    i += 3
                else:
                    parts.append(".*")
                    i += 2
            else:
                parts.append("[^/]*")
                i += 1
        elif c == "?":
            parts.append("[^/]")
            i += 1
        elif c == "[":
            start = i + 1
            negated = start < n and pattern[start] == "!"
            start += negated
            end = pattern.find("]", start + 1)
            if end == -1:
                parts.append(r"\[")
                i += 1
            else:
                chars = re.escape(pattern[start:end]).replace(r"\-", "-")
                parts.append(f"(?!/)[{'^' if negated else ''}{chars}]")
                i = end + 1
        else:
            parts.append(re.escape(c))
            i += 1
    try:
        return re.fullmatch("".join(parts), text, re.DOTALL) is not None
    except re.error:  # Invalid ranges match nothing.
        return False


def in_spec_scope(path: str, allowed_paths: list[str], workspace: str, base: str) -> bool:
    roots = (workspace, base) if base != workspace else (workspace,)
    for allowed in allowed_paths:
        clean = allowed.removeprefix("./")
        pattern = clean.rstrip("/")
        use_glob = any(ch in pattern for ch in "*?[")
        if clean.startswith("/"):
            match = glob_match if use_glob else within
            if match(path, pattern):
                return True
            continue
        for root in roots:
            prefix = root.rstrip("/") + "/"
            if use_glob:
                if path.startswith(prefix) and glob_match(path[len(prefix) :], pattern):
                    return True
            elif within(path, prefix + pattern):
                return True
    return False
