// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! Every OS without a passkey API this crate uses (Linux, ADR-0085
//! amendment of 2026-12-01): nothing is supported.

use crate::{
    Availability, CreateRequest, CreateResult, GetRequest, GetResult, PasskeyError, WindowRef,
};

pub(crate) fn availability() -> Availability {
    Availability::default()
}

pub(crate) fn create(
    _window: WindowRef,
    _request: &CreateRequest,
) -> Result<CreateResult, PasskeyError> {
    Err(PasskeyError::NotSupported)
}

pub(crate) fn get(_window: WindowRef, _request: &GetRequest) -> Result<GetResult, PasskeyError> {
    Err(PasskeyError::NotSupported)
}
