#!/usr/bin/env bash
set -euo pipefail

root="$(cd -P "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
case "${1:-}" in
    '') dry_run=false ;;
    --dry-run) dry_run=true ;;
    *) printf '%s\n' 'Usage: bash scripts/cleanup.sh [--dry-run]' >&2; exit 2 ;;
esac
if [[ $# -gt 1 || "$root" == / || ! -f "$root/Android app/ProjectHawkeye/gradlew" ]]; then
    printf '%s\n' 'Refusing cleanup outside the Project HAWKEYE root.' >&2
    exit 1
fi

validate_path() {
    local target="$1" parent
    parent="$(dirname "$target")"
    if [[ "$target" != "$root/"* || -L "$target" || "$(cd -P "$parent" && pwd -P)" != "$parent" ]]; then
        printf 'Unsafe cleanup path: %s\n' "$target" >&2
        return 1
    fi
}

validate_worktree() {
    local target="$1" changes registered
    validate_path "$target"
    registered="$(git -C "$root" worktree list --porcelain)" || return 1
    changes="$(git -C "$target" status --porcelain=v1 --untracked-files=all --ignored)" || return 1
    if [[ ! -d "$target" || -n "$changes" ]] \
        || ! grep -Fxq "worktree $target" <<< "$registered" \
        || ! git -C "$root" merge-base --is-ancestor "$(git -C "$target" rev-parse HEAD)" HEAD; then
        printf 'Worktree has local or unmerged work, or is unregistered: %s\n' "$target" >&2
        return 1
    fi
}

android="$root/Android app/ProjectHawkeye"
targets=()
worktrees=()
for target in "$root"/{.venv,.gradle,.gradle-home,.tmp,logs,artifacts} \
    "$android"/{.gradle,build,app/build}; do
    if [[ -e "$target" || -L "$target" ]]; then
        validate_path "$target"
        targets+=("$target")
    fi
done
worktree_root="$root/.worktrees"
if [[ -e "$worktree_root" || -L "$worktree_root" ]]; then
    validate_path "$worktree_root"
    if [[ ! -d "$worktree_root" ]]; then
        printf 'Expected a directory: %s\n' "$worktree_root" >&2
        exit 1
    fi
    shopt -s nullglob dotglob
    for target in "$worktree_root"/*; do
        validate_worktree "$target"
        worktrees+=("$target")
    done
fi

printf '%s\n' 'Project-local cleanup targets:'
for target in "${worktrees[@]+"${worktrees[@]}"}" "${targets[@]+"${targets[@]}"}"; do
    printf '  %s\n' "$target"
done
if [[ -d "$worktree_root" ]]; then printf '  %s (empty worktree directory)\n' "$worktree_root"; fi
if "$dry_run"; then exit 0; fi
printf '%s' 'Type yes to remove these generated files: '
if ! IFS= read -r reply || [[ "$reply" != yes ]]; then
    printf '%s\n' 'Cancelled.'
    exit 0
fi
for target in "${worktrees[@]+"${worktrees[@]}"}"; do
    validate_worktree "$target"
    git -C "$root" worktree remove -- "$target"
done
if [[ -d "$worktree_root" ]]; then
    validate_path "$worktree_root"
    rmdir -- "$worktree_root"
fi
for target in "${targets[@]+"${targets[@]}"}"; do
    validate_path "$target"
    rm -rf -- "$target"
done
