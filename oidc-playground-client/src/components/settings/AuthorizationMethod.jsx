import React from "react";
import {InfoLabel, ReactSelect} from "components";
import {authorizationMethodT} from "./Tooltips";

export class AuthorizationMethod extends React.Component {

    render() {
        return (
            <fieldset>
                <InfoLabel label="Authorization request method" toolTip={authorizationMethodT()}/>
                <ReactSelect {...this.props} options={["GET", "POST"]}/>
            </fieldset>
        );
    }
}
