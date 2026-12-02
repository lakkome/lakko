// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import type { JSX } from "solid-js";

import { Icon } from "../../ui/icons";

/** The authenticator-only note of 19.1a and 19.1c, in the warning style of
 *  the password-only notice. */
export function WarningNote(props: { readonly text: string }): JSX.Element {
  return (
    <div class="lk-warning-note" role="status">
      <span class="lk-warning-note-icon" aria-hidden="true">
        <Icon name="warning" size={20} />
      </span>
      <div class="lk-warning-note-body">{props.text}</div>
    </div>
  );
}
