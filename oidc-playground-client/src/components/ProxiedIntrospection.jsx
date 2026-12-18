import {useEffect, useState} from "react";
import {observer} from "mobx-react";
import store from "store";
import {getMockAsCalls, getMockAsConfig, getMockAsScenarios, postForeignToken, postIntrospect} from "api";
import {InfoLabel} from "./InfoLabel";
import {ReactSelect} from "./ReactSelect";
import {proxiedIntrospectionT} from "./settings/Tooltips";
import "./ProxiedIntrospection.scss";

export const ProxiedIntrospection = observer(({form}) => {
    const [scenarios, setScenarios] = useState([]);
    const [scenario, setScenario] = useState("active");
    const [mintedScenario, setMintedScenario] = useState(undefined);
    const [customToken, setCustomToken] = useState("");

    useEffect(() => {
        getMockAsScenarios()
            .then(res => setScenarios(Array.isArray(res) ? res : []))
            .catch(() => setScenarios([]));
    }, []);

    const selected = scenarios.find(s => s.value === scenario);
    const minted = scenarios.find(s => s.value === mintedScenario);

    const showResult = res => {
        store.request = res;
        store.activeTab = "Request";
        store.apiCall = false;
    };

    const handleError = endpoint => err => {
        if (err && err.json) {
            err.json().then(res => store.message =
                `Exception returned from endpoint ${endpoint}. Error: ${res.error} (${res.status}). Cause ${JSON.stringify(res.message)}`);
        } else {
            store.message = `Exception returned from endpoint ${endpoint}`;
        }
    };

    const introspect = token => {
        return postIntrospect({...(form || {}), token})
            .then(showResult)
            .catch(handleError("introspect"));
    };

    const handleMint = () => postForeignToken(scenario)
        .then(res => {
            store.foreignAccessToken = res.result.foreign_access_token;
            setMintedScenario(res.result.scenario);
            showResult(res);
        })
        .catch(handleError("foreign_token"));

    const handleCalls = () => getMockAsCalls().then(showResult).catch(handleError("mock-as/calls"));

    const handleConfig = () => getMockAsConfig().then(showResult).catch(handleError("mock-as/config"));

    return (
        <div className="block proxied-introspection">
            <fieldset>
                <InfoLabel label="Mock AS scenario" toolTip={proxiedIntrospectionT()}/>
                <ReactSelect value={scenario}
                             options={scenarios.map(s => s.value)}
                             onChange={setScenario}/>
                {selected && <p className="scenario-info">
                    {selected.description}. Expected: <strong>{selected.expected}</strong>
                    {selected.as_called ? ", the mock AS is called" : ", the mock AS is not called"}.
                </p>}
            </fieldset>
            <div className="button-group">
                <button type="button"
                        className="button blue mint-foreign-token"
                        onClick={handleMint}>Mint foreign token
                </button>
                <button type="button"
                        className="button introspect-foreign-token"
                        disabled={!store.foreignAccessToken}
                        onClick={() => introspect(store.foreignAccessToken)}>Introspect foreign token
                </button>
                <button type="button"
                        className="button mock-as-calls"
                        onClick={handleCalls}>Mock AS calls
                </button>
                <button type="button"
                        className="button mock-as-config"
                        onClick={handleConfig}>oidcng config
                </button>
            </div>
            {minted && <p className="scenario-info minted">
                Minted token scenario: <strong>{minted.value}</strong>, expected: <strong>{minted.expected}</strong>
            </p>}
            <fieldset>
                <InfoLabel label="Custom access token" toolTip={proxiedIntrospectionT()}/>
                <textarea value={customToken}
                          rows={4}
                          placeholder="Paste an access token of a (real) trusted Authorization Server"
                          onChange={e => setCustomToken(e.target.value)}/>
            </fieldset>
            <div className="button-group">
                <button type="button"
                        className="button introspect-custom-token"
                        disabled={!customToken.trim()}
                        onClick={() => introspect(customToken.trim())}>Introspect custom token
                </button>
            </div>
        </div>
    );
});
